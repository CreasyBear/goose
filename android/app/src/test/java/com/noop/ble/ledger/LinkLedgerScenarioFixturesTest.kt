package com.noop.ble.ledger

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import com.noop.ble.SyntheticStrap
import com.noop.ble.SyntheticStrapGattOps
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.ble.lastClockOffsetMeasurement
import com.noop.ble.lastLiveBiometricObservation
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.prefs.NoopPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Deterministic scenario ledger fixture parity tests (`connect`, `bond_refusal`, `silent_history`,
 * `reconnect`, issue #91) plus end-to-end [WhoopBleClient] + [SyntheticStrap] hook verification
 * (ledger lifecycle, post-`SET_CLOCK` RTT midpoint offset, `TsSource.PHONE_LIVE_RX`, firmware
 * capability snapshots, and zero ACK 23 by default).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LinkLedgerScenarioFixturesTest {

    private fun loadFixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/ledger/$name.json")) {
            "missing ledger fixture /ledger/$name.json"
        }.bufferedReader().readText()

    private fun feedPacedRr(
        acc: LinkSessionAccumulator,
        startMs: Long,
        seconds: Int,
        rawBeatValue: Int,
        hrBpm: Int = 60,
    ) {
        for (i in 0..seconds) {
            acc.recordPacketType("STD_HR_2A37")
            acc.recordLiveRrPacket(
                rxAtMs = startMs + i * 1_000L,
                hrBpm = hrBpm,
                rrRawValues = listOf(rawBeatValue),
            )
        }
    }

    @Test
    fun connectScenarioMatchesCommittedFixtureByteForByte() {
        val store = InMemoryLinkLedger()
        val acc = LinkSessionAccumulator(
            linkId = "scenario-connect-1",
            startedAtMs = 1_800_000_000_000L,
            deviceId = "AA:BB:CC:DD:EE:FF",
            hardwareFamily = "whoop5",
            initialBondState = "BOND_NONE",
        )
        acc.setBondState("BOND_BONDED_ENCRYPTED")
        acc.setHelloDecoded(107, 0L)
        acc.setFirmware("50.41.1.0", LinkIdentity.FW_SOURCE_HELLO)
        acc.setDisAttempt(bonded = true)
        acc.setDis(model = "MG", hwRev = "WS50_r03", fwRev = "50.41.1.0", serial = "5AM1234567", variant = "MG")
        acc.setDisState(LinkIdentity.DIS_COMPLETE)
        acc.recordPacketType("COMMAND_RESPONSE", 3)
        acc.recordClockMeasurement(
            ClockOffsetCalculator.compute(
                sendAtMs = 1_800_000_001_000L,
                recvAtMs = 1_800_000_001_240L,
                strapClockMs = 1_800_000_001_000L,
                postSetClock = true,
            ),
        )
        feedPacedRr(acc, startMs = 1_800_000_002_000L, seconds = 30, rawBeatValue = 1000)
        acc.recordPacketType("METADATA", 2)
        acc.recordPacketType("HISTORICAL_DATA", 42)
        acc.recordHistoryServed(42)

        store.upsert(acc.finish(endedAtMs = 1_800_000_060_000L, disconnectReason = "intentional"))

        val actual = store.exportRedactedJson()
        assertEquals(loadFixture("connect"), actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
    }

    @Test
    fun bondRefusalScenarioMatchesCommittedFixtureByteForByte() {
        val store = InMemoryLinkLedger()
        val acc = LinkSessionAccumulator(
            linkId = "scenario-bond-refusal-1",
            startedAtMs = 1_800_000_100_000L,
            deviceId = "AA:BB:CC:DD:EE:FF",
            hardwareFamily = "whoop5",
            initialBondState = "BOND_NONE",
        )
        acc.setBondState("BOND_REFUSED")
        acc.setBondRefusal(LinkIdentity.BOND_REFUSAL_SMP_AUTH)
        feedPacedRr(acc, startMs = 1_800_000_101_000L, seconds = 4, rawBeatValue = 1000)

        store.upsert(acc.finish(endedAtMs = 1_800_000_115_000L, disconnectReason = "bond-refused"))

        val actual = store.exportRedactedJson()
        assertEquals(loadFixture("bond_refusal"), actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
    }

    @Test
    fun silentHistoryScenarioMatchesCommittedFixtureByteForByte() {
        val store = InMemoryLinkLedger()
        val acc = LinkSessionAccumulator(
            linkId = "scenario-silent-history-1",
            startedAtMs = 1_800_000_200_000L,
            deviceId = "AA:BB:CC:DD:EE:FF",
            hardwareFamily = "whoop5",
            initialBondState = "BOND_NONE",
        )
        // A 109-byte hello is not decoded, so this link's firmware can only be the DIS string.
        acc.setBondState("BOND_BONDED_ENCRYPTED")
        acc.setHelloUnknownShape(109, "01520300000080a44b6b00000000")
        acc.setDisAttempt(bonded = true)
        acc.setDis(fwRev = "50.42.0.0")
        acc.setFirmware("50.42.0.0", LinkIdentity.FW_SOURCE_DIS)
        acc.setDisState(LinkIdentity.DIS_PARTIAL)
        acc.recordPacketType("COMMAND_RESPONSE", 2)
        acc.recordClockMeasurement(
            ClockOffsetCalculator.compute(
                sendAtMs = 1_800_000_201_000L,
                recvAtMs = 1_800_000_201_100L,
                strapClockMs = 1_800_000_201_000L,
                postSetClock = true,
            ),
        )
        feedPacedRr(acc, startMs = 1_800_000_202_000L, seconds = 30, rawBeatValue = 1000)
        acc.recordHistoryRequested()
        acc.recordGap() // backfill timeout with zero history served
        acc.recordHistoryRequestTimedOut()

        store.upsert(acc.finish(endedAtMs = 1_800_000_270_000L, disconnectReason = "intentional"))
        // The fixture's point, re-read against the evidence rule: asked, the window ran out, not one frame
        // came back, and live HR was flowing throughout. That, and only that, is `history: no`.
        val verdict = acc.capabilityObservation(1_800_000_270_000L, endOfLink = true)!!
        assertEquals(TriState.NO, verdict.historyServed)
        assertEquals(TriState.YES, verdict.liveHrServed)
        assertEquals(TriState.NO, verdict.helloDecoded)

        val actual = store.exportRedactedJson()
        assertEquals(loadFixture("silent_history"), actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
    }

    @Test
    fun reconnectScenarioMatchesCommittedFixtureByteForByte() {
        val store = InMemoryLinkLedger()
        val first = LinkSessionAccumulator(
            linkId = "scenario-reconnect-1",
            startedAtMs = 1_800_000_300_000L,
            deviceId = "10:20:30:40:50:99",
            hardwareFamily = "whoop4",
            initialBondState = "BOND_NONE",
        )
        first.recordGap()
        store.upsert(first.finish(endedAtMs = 1_800_000_304_000L, disconnectReason = "status=8"))

        val second = LinkSessionAccumulator(
            linkId = "scenario-reconnect-2",
            startedAtMs = 1_800_000_310_000L,
            deviceId = "10:20:30:40:50:99",
            hardwareFamily = "whoop4",
            initialBondState = "BOND_NONE",
        )
        second.setBondState("BOND_BONDED_ENCRYPTED")
        second.setFirmware("41.17.6.0", LinkIdentity.FW_SOURCE_HELLO)
        second.recordPacketType("COMMAND_RESPONSE", 3)
        second.recordClockMeasurement(
            ClockOffsetCalculator.compute(
                sendAtMs = 1_800_000_311_000L,
                recvAtMs = 1_800_000_311_100L,
                strapClockMs = 1_800_000_311_200L,
                postSetClock = true,
            ),
        )
        feedPacedRr(second, startMs = 1_800_000_312_000L, seconds = 300, rawBeatValue = 1024)
        second.recordPacketType("METADATA", 2)
        second.recordPacketType("HISTORICAL_DATA", 18)
        second.recordHistoryServed(18)
        store.upsert(second.finish(endedAtMs = 1_800_000_620_000L, disconnectReason = "intentional"))

        val actual = store.exportRedactedJson()
        assertEquals(loadFixture("reconnect"), actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
    }

    /** An unbonded link whose DIS strings do not decide the variant (#103). */
    @Test
    fun disAmbiguousScenarioMatchesCommittedFixtureByteForByte() {
        val store = InMemoryLinkLedger()
        val acc = LinkSessionAccumulator("scenario-dis-ambiguous-1", 1_800_000_400_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
        acc.setBondState("BOND_REFUSED")
        acc.setBondRefusal(LinkIdentity.BOND_REFUSAL_HELLO_UNANSWERED)
        acc.setDisAttempt(bonded = false)
        acc.setDis(model = "ambiguous", hwRev = "WS50_r03", fwRev = "50.41.1.0", serial = "MGB7654321", variant = LinkIdentity.VARIANT_UNRESOLVED)
        acc.setFirmware("50.41.1.0", LinkIdentity.FW_SOURCE_DIS)
        acc.setDisState(LinkIdentity.DIS_COMPLETE)
        feedPacedRr(acc, startMs = 1_800_000_401_000L, seconds = 10, rawBeatValue = 1000)
        store.upsert(acc.finish(endedAtMs = 1_800_000_420_000L, disconnectReason = "intentional"))

        val actual = store.exportRedactedJson()
        assertEquals(loadFixture("dis_ambiguous"), actual)
        assertFalse("only the three-character prefix is stored", actual.contains("MGB7654321"))
        assertTrue(actual.contains("\"dis_serial_prefix\": \"MGB\""))
        assertTrue(actual.contains("\"variant\": \"unresolved\""))
    }

    /** DIS with no serial characteristic: the model, hardware and firmware behind it are still read. */
    @Test
    fun disNoSerialScenarioMatchesCommittedFixtureByteForByte() {
        val store = InMemoryLinkLedger()
        val acc = LinkSessionAccumulator("scenario-dis-no-serial-1", 1_800_000_500_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
        acc.setDisAttempt(bonded = false)
        acc.setDis(model = "MG", hwRev = "WS50_r03", fwRev = "50.41.1.0", variant = "MG")
        acc.setFirmware("50.41.1.0", LinkIdentity.FW_SOURCE_DIS)
        acc.setDisState(LinkIdentity.DIS_PARTIAL)
        store.upsert(acc.finish(endedAtMs = 1_800_000_510_000L, disconnectReason = "status=8"))

        val actual = store.exportRedactedJson()
        assertEquals(loadFixture("dis_no_serial"), actual)
        assertTrue(actual.contains("\"dis_serial_prefix\": null"))
        assertTrue(actual.contains("\"dis_state\": \"partial\""))
    }

    /** F07: the hello only ever answered PENDING. Nothing about firmware or shape is recorded from it. */
    @Test
    fun helloPendingOnlyScenarioMatchesCommittedFixtureByteForByte() {
        val store = InMemoryLinkLedger()
        val acc = LinkSessionAccumulator("scenario-hello-pending-1", 1_800_000_600_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
        acc.setBondState("BOND_BONDED_ENCRYPTED")
        acc.setHelloPending()
        acc.setHelloPending()
        acc.recordPacketType("COMMAND_RESPONSE", 2)
        store.upsert(acc.finish(endedAtMs = 1_800_000_630_000L, disconnectReason = "status=8"))

        val actual = store.exportRedactedJson()
        assertEquals(loadFixture("hello_pending_only"), actual)
        assertTrue(actual.contains("\"hello_state\": \"pending\""))
        assertTrue(actual.contains("\"hello_shape_bytes\": null"))
        assertTrue(actual.contains("\"firmware_version\": null"))
        assertNull("no firmware, so no capability row", acc.capabilityObservation(1_800_000_630_000L, endOfLink = true))
    }

    /** A 109-byte hello: length and a bounded window kept as evidence, firmware from DIS, a recorded `no`. */
    @Test
    fun hello109ScenarioMatchesCommittedFixtureByteForByte() {
        val store = InMemoryLinkLedger()
        val acc = LinkSessionAccumulator("scenario-hello-109-1", 1_800_000_700_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
        val cmd = Framing.puffinCommandFrame(SyntheticStrap.CMD_GET_HELLO, seq = 4, payload = byteArrayOf(0, 0, 0, 0))
        val reply = SyntheticStrap(helloLength = 109, wallStartUnix = 1_800_000_700L).onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmd)
            .filterIsInstance<SyntheticStrap.StrapEvent.Notification>().single().value
        val parsed = Framing.parseFrame(reply, DeviceFamily.WHOOP5).parsed
        assertEquals("unknown_shape", parsed["hello_state"])
        assertNull(parsed["fw_version"])
        acc.setBondState("BOND_BONDED_ENCRYPTED")
        acc.setHelloUnknownShape(parsed["hello_len"] as Int, parsed["hello_window"] as String)
        acc.recordPacketType("COMMAND_RESPONSE")
        acc.setDisAttempt(bonded = true)
        acc.setDis(model = "MG", hwRev = "WS50_r03", fwRev = "50.41.1.0", serial = "5AM1234567", variant = "MG")
        acc.setFirmware("50.41.1.0", LinkIdentity.FW_SOURCE_DIS)
        acc.setDisState(LinkIdentity.DIS_COMPLETE)
        store.upsert(acc.finish(endedAtMs = 1_800_000_730_000L, disconnectReason = "intentional"))

        val actual = store.exportRedactedJson()
        assertEquals(loadFixture("hello_109"), actual)
        assertTrue(actual.contains("\"hello_shape_bytes\": 109"))
        assertTrue(actual.contains("\"fw_source\": \"dis\""))
        assertFalse("REDACTED placeholder from the identity blocks must not appear", actual.contains("REDACTED"))
        assertEquals(TriState.NO, acc.capabilityObservation(1_800_000_730_000L, endOfLink = true)!!.helloDecoded)
    }

    /** #100: the seven listed types, an R17-shaped stream under 43, and an unknown 99. */
    @Test
    fun packetInventoryScenarioMatchesCommittedFixtureByteForByte() {
        val store = InMemoryLinkLedger()
        val start = 1_800_000_800_000L
        val acc = LinkSessionAccumulator(
            "scenario-packet-inventory-1", start, "AA:BB:CC:DD:EE:FF", "whoop5", startedElapsedMs = 50_000L,
        )
        acc.setBondState("BOND_BONDED_ENCRYPTED")
        fun frame(type: Int, atMs: Long, stream: com.noop.protocol.PacketStreamKey? = null) {
            val elapsed = 50_000L + atMs
            acc.recordFramedPacket(type, stream, acc.receiptWallMs(elapsed), elapsed)
        }
        // Three passes, in a different order each time: the bytes depend on what was seen, not on when.
        val types = listOf(40, 43, 48, 49, 50, 51, 52, 99)
        types.forEachIndexed { i, t -> frame(t, 1_000L + i * 100L, if (t == 43) com.noop.protocol.PacketStreamKey(43, 17) else null) }
        types.reversed().forEachIndexed { i, t -> frame(t, 5_000L + i * 100L) }
        repeat(10) { i -> frame(40, 10_000L + i * 1_000L) }
        store.upsert(acc.finish(endedAtMs = acc.receiptWallMs(50_000L + 30_000L), disconnectReason = "intentional"))

        val actual = store.exportRedactedJson()
        assertEquals(loadFixture("packet_inventory"), actual)
        assertTrue(LinkLedgerRedactor.findPiiLeaks(actual).isEmpty())
        assertTrue(actual.contains("\"unknown_types\":[99]"))
        val parsed = LinkLedgerExport.fromJson(actual).single()
        assertEquals(setOf(40, 43, 48, 49, 50, 51, 52, 99), parsed.packetInventory.types.keys)
        assertEquals(12L, parsed.packetInventory.types[40]!!.count)
        assertEquals(actual, LinkLedgerExport.toRedactedJson(listOf(parsed)))
        // The inventory lives beside the legacy counters, which this link never touched.
        assertTrue(actual.contains("\"packet_type_counts\": {}"))
    }

    /** An export written before W1.3 has no `packet_inventory` or v4 time-base keys. It still parses losslessly. */
    @Test
    fun aPreW13ExportWithoutPacketInventoryParsesLosslessly() {
        val old = loadFixture("pre_w13_connect")
        assertFalse(old.contains("packet_inventory"))
        assertFalse(old.contains("clock_status"))
        assertFalse(old.contains("rr_window_ms"))
        val parsed = LinkLedgerExport.fromJson(old)
        val row = parsed.single()
        assertEquals(PacketInventory.EMPTY, row.packetInventory)
        assertEquals(120L, row.clockOffsetMs)
        assertEquals(240L, row.clockRttMs)
        assertNull(row.clockStatus)
        assertEquals(1.0, row.rrUnitRatio!!, 1e-9)
        assertEquals(RrUnitVerdict.MS_1000, row.rrUnitVerdict)
        assertNull(row.rrWindowMs)
        assertNull(row.rrBeatCount)
        assertEquals(mapOf("COMMAND_RESPONSE" to 3, "HISTORICAL_DATA" to 42, "METADATA" to 2, "STD_HR_2A37" to 31), row.packetTypeCounts)
        assertEquals(1_800_000_060_000L, row.endedAtMs)
        // Re-exported under v4 rules, a legacy R-R ratio without window length is stripped by sanitized().
        val reexported = LinkLedgerExport.toRedactedJson(parsed)
        assertTrue(reexported.contains("\"clock_status\": null"))
        assertTrue(reexported.contains("\"rr_window_ms\": null"))
        assertTrue(reexported.contains("\"rr_unit_ratio\": null"))
    }

    @Test
    fun accumulatorPersists1700msLagZeroClockSentinelAndRejectsBrokenRrWindows() {
        val store = InMemoryLinkLedger()
        val acc = LinkSessionAccumulator("acc-clock-1", 1_800_000_000_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
        // An answer that matches none of our requests must not touch the row.
        assertFalse(
            acc.recordClockMeasurement(
                ClockSyncExchangeTracker().onGetClockReply(
                    strapClockSec = 1_800_000_000L, wallRecvMs = 1_800_000_000_040L, monoRecvMs = 40L, respSeq = 7,
                ),
            ),
        )
        assertNull(acc.snapshot().clockStatus)
        assertNull(acc.snapshot().clockOffsetMs)

        // A 1700 ms lag lands and persists.
        assertTrue(
            acc.recordClockMeasurement(
                ClockOffsetCalculator.compute(
                    sendAtMs = 1_800_000_001_679L,
                    recvAtMs = 1_800_000_001_721L,
                    strapClockMs = 1_800_000_000_000L,
                    postSetClock = true,
                ),
            ),
        )
        store.upsert(acc.snapshot())
        val savedValid = store.findById("acc-clock-1")!!
        assertEquals(1_700L, savedValid.clockOffsetMs)
        assertEquals(42L, savedValid.clockRttMs)
        assertEquals(ClockOffsetReason.VALID, savedValid.clockStatus)

        // A later invalid measurement never overwrites an already-valid measurement on the same link.
        assertFalse(
            acc.recordClockMeasurement(
                ClockOffsetCalculator.computeFromStrapSeconds(
                    sendAtMs = 1_800_000_002_000L,
                    recvAtMs = 1_800_000_002_050L,
                    strapClockSec = 0L,
                    postSetClock = true,
                ),
            ),
        )
        assertEquals(ClockOffsetReason.VALID, acc.snapshot().clockStatus)
        assertEquals(1_700L, acc.snapshot().clockOffsetMs)

        // Fresh link with zero-seconds reply stores explicit SENTINEL_ZERO_CLOCK + null offset + RTT.
        val zeroAcc = LinkSessionAccumulator("acc-clock-zero", 1_800_000_100_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
        assertTrue(
            zeroAcc.recordClockMeasurement(
                ClockOffsetCalculator.computeFromStrapSeconds(
                    sendAtMs = 1_800_000_101_000L,
                    recvAtMs = 1_800_000_101_064L,
                    strapClockSec = 0L,
                    postSetClock = true,
                ),
            ),
        )
        store.upsert(zeroAcc.snapshot())
        val savedZero = store.findById("acc-clock-zero")!!
        assertNull(savedZero.clockOffsetMs)
        assertEquals(64L, savedZero.clockRttMs)
        assertEquals(ClockOffsetReason.SENTINEL_ZERO_CLOCK, savedZero.clockStatus)

        // Missing-beats 300 s window leaves all four R-R fields null.
        val missingAcc = LinkSessionAccumulator("acc-rr-missing", 1_800_000_200_000L, "AA:BB:CC:DD:EE:FF", "whoop5")
        for (sec in 0..300) {
            val rr = if (sec == 150) emptyList() else listOf(1000)
            assertFalse(missingAcc.recordLiveRrPacket(10_000L + sec * 1_000L, 60, rr))
        }
        val missingSnap = missingAcc.snapshot()
        assertNull(missingSnap.rrUnitRatio)
        assertNull(missingSnap.rrUnitVerdict)
        assertNull(missingSnap.rrWindowMs)
        assertNull(missingSnap.rrBeatCount)
    }

    @Test
    fun whoopBleClientHooksRecordLedgerClockOffsetProvenanceAndZeroAck23() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        assertFalse(NoopPrefs.historyAckEnabled(ctx))

        val baseWallMs = 1_800_000_000_000L
        val looperStartMs = android.os.SystemClock.uptimeMillis()
        val testClock = object : LinkClock {
            override fun monoMs(): Long = android.os.SystemClock.uptimeMillis() - looperStartMs
            override fun wallMs(): Long = baseWallMs + monoMs()
        }

        val addr = "AA:BB:CC:DD:EE:FF"
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addr)
        val strap = SyntheticStrap(
            bondRefused = false,
            helloLength = 107,
            clockLagMs = 1_700L,
            clockSubseconds = true,
            wallStartUnix = baseWallMs / 1_000L,
        )
        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        hr.addDescriptor(BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), 0))
        val resp = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        // Every ledger write records which thread it ran on: none may be the main (GATT callback) thread.
        val upsertsOnMain = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val backing = InMemoryLinkLedger()
        val ledger = object : LinkLedgerStore by backing {
            override fun upsert(record: LinkLedgerRecord): LinkLedgerRecord {
                upsertsOnMain += (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
                return backing.upsert(record)
            }
        }
        val fwStore = InMemoryFirmwareCapabilityStore(ledger)
        lateinit var client: WhoopBleClient
        lateinit var ops: SyntheticStrapGattOps

        fun field(name: String): Any? = com.noop.ble.BleTestAccess.getField(client, name)
        fun set(name: String, v: Any?) = com.noop.ble.BleTestAccess.setField(client, name, v)
        fun priv(name: String, types: Array<Class<*>>, args: Array<Any?>) =
            com.noop.ble.BleTestAccess.invokeMethod(client, name, types, *args)

        client = WhoopBleClient(
            ctx,
            gattOpsFactory = { g ->
                SyntheticStrapGattOps(
                    strap,
                    g,
                    field("gattCallback") as BluetoothGattCallback,
                    listOf(cmd, hr, resp).associateBy { it.uuid },
                ).also { ops = it }
            },
            bleLooper = Looper.getMainLooper(),
        )
        client.diagnosticLinkLedger = ledger
        client.assembly.diagnostics.firmwareCapabilityStore = fwStore
        client.assembly.diagnostics.linkClock = testClock

        priv("startScan", arrayOf(WhoopModel::class.java, Boolean::class.java), arrayOf(WhoopModel.WHOOP5_MG, false))
        priv("connectToDevice", arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), arrayOf(device, false, true))
        val gatt = field("gatt") as BluetoothGatt
        val callback = field("gattCallback") as BluetoothGattCallback

        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        set("cmdCharacteristic", cmd)
        set("connectedFamily", DeviceFamily.WHOOP5)
        set("sessionStarted", true)
        client.onBondStateChanged(BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED, addr)

        priv("writeClientHello", arrayOf(BluetoothGatt::class.java, BluetoothGattCharacteristic::class.java), arrayOf(gatt, cmd))
        @Suppress("UNCHECKED_CAST")
        (field("cccdQueue") as java.util.Queue<BluetoothGattCharacteristic>).add(hr)
        priv("drainCccdQueue", arrayOf(BluetoothGatt::class.java), arrayOf(gatt))
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)

        // Issue SET_CLOCK + GET_CLOCK through real client.send() and let SyntheticStrap reply on fd4b0003.
        client.assembly.commands.strapClock.write {
            client.send(CommandNumber.SET_CLOCK, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0), withResponse = true)
        }
        client.send(CommandNumber.GET_CLOCK, byteArrayOf(), withResponse = true)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)

        // Deliver a GET_HELLO(145) 107-byte reply from SyntheticStrap through handleFrame.
        val helloCmd = Framing.puffinCommandFrame(SyntheticStrap.CMD_GET_HELLO, seq = 4, payload = byteArrayOf(0, 0, 0, 0))
        val helloReply = strap.onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, helloCmd)
            .filterIsInstance<SyntheticStrap.StrapEvent.Notification>().single().value
        callback.onCharacteristicChanged(gatt, resp, helloReply)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)

        // Verify live provenance tagging before disconnect.
        val lastObs = client.assembly.lastLiveBiometricObservation()
        assertNotNull("Expected live 0x2A37 observation tagged", lastObs)
        assertEquals(TsSource.PHONE_LIVE_RX, lastObs!!.tsSource)
        assertTrue(lastObs.phoneRxAtMs > 0L)

        // Verify post-SET_CLOCK RTT midpoint offset was captured within +/-1 ms of 1700 ms lag.
        val clockMeas = client.assembly.lastClockOffsetMeasurement()
        assertNotNull("Expected GET_CLOCK RTT offset measurement", clockMeas)
        assertTrue("Clock measurement should be valid: $clockMeas", clockMeas!!.valid)
        assertTrue(clockMeas.postSetClock)
        assertTrue("expected offset within 1700 +/- 1 ms, got ${clockMeas.offsetMs}", kotlin.math.abs(clockMeas.offsetMs!! - 1_700L) <= 1L)

        // Disconnect and assert finalized ledger record + firmware capability snapshot + zero ACK 23.
        // Mid-link, before any disconnect, the open row is already on disk with clock offset & status.
        client.awaitDiagnosticWrites()
        val open = ledger.all().single()
        assertNull("the link is still up", open.endedAtMs)
        assertEquals("decoded", open.helloState)
        assertEquals("50.0.0.1", open.firmwareVersion)
        assertEquals(ClockOffsetReason.VALID, open.clockStatus)
        assertTrue("open row clockOffsetMs=${open.clockOffsetMs}", kotlin.math.abs(open.clockOffsetMs!! - 1_700L) <= 1L)

        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        client.awaitDiagnosticWrites()
        assertEquals(1, ledger.count())
        assertTrue("start, clock, settled hello and end are written (count=${upsertsOnMain.size})", upsertsOnMain.size in 4..6)
        assertTrue("no ledger write on the GATT callback thread", upsertsOnMain.none { it })
        val rec = ledger.all().single()
        assertEquals(open.linkId, rec.linkId)
        assertEquals("decoded", rec.helloState)
        assertEquals("hello", rec.fwSource)
        assertEquals("50.0.0.1", rec.firmwareVersion)
        assertNull("first firmware for this strap is not a change", rec.firmwareChangedFrom)
        assertNull(rec.helloHexWindow)
        // The capability row: keyed by the opaque device key and the source, counted once, at the end.
        val cap = fwStore.find(rec.deviceKey, "hello", "50.0.0.1")
        assertNotNull("capability row for the hello-decoded firmware", cap)
        assertEquals(1, cap!!.observedLinkCount)
        assertEquals(TriState.YES, cap.helloDecoded)
        assertEquals(TriState.YES, cap.liveHrServed)
        assertEquals(TriState.YES, cap.encryptedBond)
        assertEquals(TriState.YES, cap.clockReadback)
        assertEquals("history was never requested on this link", TriState.UNKNOWN, cap.historyServed)
        assertEquals(TriState.UNKNOWN, cap.certificateEventsSeen)
        assertEquals(LinkDeviceKey.of(addr), rec.deviceKey)
        assertEquals(rec to cap, client.linkIdentitySnapshot()?.let { it.row to it.capability })
        assertEquals("AA:XX:XX:XX:XX:FF", rec.redactedDeviceId)
        assertEquals("whoop5", rec.hardwareFamily)
        assertEquals("BOND_BONDED_ENCRYPTED", rec.bondState)
        assertEquals(107, rec.helloShapeBytes)
        assertEquals(ClockOffsetReason.VALID, rec.clockStatus)
        assertTrue("persisted offset=${rec.clockOffsetMs}", kotlin.math.abs(rec.clockOffsetMs!! - 1_700L) <= 1L)
        assertNotNull(rec.clockRttMs)
        assertTrue((rec.packetTypeCounts["STD_HR_2A37"] ?: 0) > 0)
        assertTrue((rec.packetTypeCounts["COMMAND_RESPONSE"] ?: 0) >= 2)
        // #100 beside it: the same replies by raw type byte, 0x2A37 not among them, nothing unknown.
        assertEquals(rec.packetTypeCounts["COMMAND_RESPONSE"]!!.toLong(), rec.packetInventory.types[36]!!.count)
        assertEquals(setOf(36), rec.packetInventory.types.keys)
        assertFalse(rec.packetInventory.hasUnknown)
        rec.packetInventory.types.values.forEach { seen ->
            assertTrue(rec.startedAtMs <= seen.firstSeenMs && seen.firstSeenMs <= seen.lastSeenMs && seen.lastSeenMs <= rec.endedAtMs!!)
        }
        assertNotNull(rec.endedAtMs)

        // Export must be leak-free.
        val exported = ledger.exportRedactedJson()
        assertTrue(LinkLedgerRedactor.findPiiLeaks(exported).isEmpty())
        assertFalse(exported.contains(addr))

        // Zero ACK 23 frames sent on default install.
        val ack23Writes = ops.writes.count {
            it.size > 10 && (it[10].toInt() and 0xFF) == CommandNumber.HISTORICAL_DATA_RESULT.rawValue
        }
        assertEquals("Zero ACK 23 frames permitted by default", 0, ack23Writes)
    }

    @Test
    fun whoopBleClientPersistsZeroClockSentinelAndInvalidatesRrOnContactMalformedAndLiveWristOff() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()

        var monoNow = 10_000L
        val baseWall = 1_800_000_000_000L
        val manualClock = object : LinkClock {
            override fun wallMs(): Long = baseWall + monoNow
            override fun monoMs(): Long = monoNow
        }

        val addr = "AA:BB:CC:DD:EE:FF"
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addr)
        val strap = SyntheticStrap(
            bondRefused = false,
            withheldResponses = setOf(CommandNumber.SET_CLOCK.rawValue, CommandNumber.GET_CLOCK.rawValue),
        )
        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val resp = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val ev = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_EVENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        val ledger = InMemoryLinkLedger()
        val fwStore = InMemoryFirmwareCapabilityStore(ledger)
        lateinit var client: WhoopBleClient
        lateinit var ops: SyntheticStrapGattOps

        fun field(name: String): Any? = com.noop.ble.BleTestAccess.getField(client, name)
        fun set(name: String, v: Any?) = com.noop.ble.BleTestAccess.setField(client, name, v)
        fun priv(name: String, types: Array<Class<*>>, args: Array<Any?>) =
            com.noop.ble.BleTestAccess.invokeMethod(client, name, types, *args)

        client = WhoopBleClient(
            ctx,
            gattOpsFactory = { g ->
                SyntheticStrapGattOps(
                    strap,
                    g,
                    field("gattCallback") as BluetoothGattCallback,
                    listOf(cmd, hr, resp, ev).associateBy { it.uuid },
                ).also { ops = it }
            },
            bleLooper = Looper.getMainLooper(),
        )
        client.diagnosticLinkLedger = ledger
        client.assembly.diagnostics.firmwareCapabilityStore = fwStore
        client.assembly.diagnostics.linkClock = manualClock

        priv("startScan", arrayOf(WhoopModel::class.java, Boolean::class.java), arrayOf(WhoopModel.WHOOP5_MG, false))
        priv("connectToDevice", arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), arrayOf(device, false, true))
        val gatt = field("gatt") as BluetoothGatt
        val callback = field("gattCallback") as BluetoothGattCallback

        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        set("cmdCharacteristic", cmd)
        set("connectedFamily", DeviceFamily.WHOOP5)
        set("sessionStarted", true)

        // A 600 ms ATT queue delay must not be counted in the RTT of the accepted GET_CLOCK.
        client.assembly.commands.strapClock.write { client.send(CommandNumber.SET_CLOCK, ByteArray(8), withResponse = true) }
        client.send(CommandNumber.GET_CLOCK, byteArrayOf(), withResponse = true)
        ShadowLooper.idleMainLooper()
        fun clockTrace() = ops.writes.map { it[10].toInt() and 0xFF }
        assertEquals(listOf(10), clockTrace())
        monoNow += 600L
        callback.onCharacteristicWrite(gatt, cmd, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(10, 11), clockTrace())
        val echo = ops.writes.last()[9]
        fun zeroReply(hostSeq: Byte) =
            SyntheticStrap.sealInner(byteArrayOf(36, 1, 11, hostSeq, 1, 0, 0, 0, 0))
        monoNow += 20L
        val oldGatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        callback.onCharacteristicChanged(oldGatt, resp, zeroReply(echo))
        callback.onCharacteristicChanged(gatt, resp, zeroReply((echo + 1).toByte()))
        ShadowLooper.idleMainLooper()
        assertNull(client.activeLinkLedgerSnapshot()?.clockStatus)
        monoNow += 22L
        callback.onCharacteristicChanged(gatt, resp, zeroReply(echo))
        ShadowLooper.idleMainLooper()
        client.awaitDiagnosticWrites()
        val midRow = ledger.all().single()
        assertEquals(ClockOffsetReason.SENTINEL_ZERO_CLOCK, midRow.clockStatus)
        assertNull(midRow.clockOffsetMs)
        assertEquals(42L, midRow.clockRttMs)

        // Helper frames for 0x2A37 (60 bpm, 1000 ms = 0x03E8 LE).
        val validHr = byteArrayOf(0x16, 60, 0xE8.toByte(), 0x03)           // contact SUPPORTED_DETECTED
        val unknownContactHr = byteArrayOf(0x10, 60, 0xE8.toByte(), 0x03)
        val contactLostHr = byteArrayOf(0x14, 60, 0xE8.toByte(), 0x03)     // contact SUPPORTED_NOT_DETECTED
        val malformedHr = byteArrayOf(0x16, 60, 0xE8.toByte())             // odd dangling R-R byte
        val wristOffInner = byteArrayOf(
            48, 1, 10, 0, // type=EVENT(48), seq=1, event=WRIST_OFF(10), pad
            0, 0, 0, 0,   // ts placeholder
        )
        val wristOffFrame = SyntheticStrap.sealInner(wristOffInner)

        fun feedHr(seconds: Int, data: ByteArray = validHr) {
            repeat(seconds) {
                monoNow += 1_000L
                callback.onCharacteristicChanged(gatt, hr, data)
                ShadowLooper.idleMainLooper()
            }
        }

        // 2) 160 s + contact loss (0x14) + 140 s -> must NOT store a ratio.
        feedHr(160)
        monoNow += 1_000L
        callback.onCharacteristicChanged(gatt, hr, contactLostHr)
        ShadowLooper.idleMainLooper()
        feedHr(140)
        assertNull("contact loss must invalidate active R-R window", client.activeLinkLedgerSnapshot()?.rrUnitRatio)

        // 3) Malformed 0x2A37 + 160 s -> must NOT store a ratio.
        monoNow += 1_000L
        callback.onCharacteristicChanged(gatt, hr, malformedHr)
        ShadowLooper.idleMainLooper()
        feedHr(160)
        assertNull("malformed 0x2A37 must invalidate active R-R window", client.activeLinkLedgerSnapshot()?.rrUnitRatio)

        // 4) A live WRIST_OFF blocks even a full window until actual wear evidence returns.
        monoNow += 1_000L
        callback.onCharacteristicChanged(gatt, ev, wristOffFrame)
        ShadowLooper.idleMainLooper()
        feedHr(301, unknownContactHr)
        assertNull("unknown contact cannot clear a live WRIST_OFF", client.activeLinkLedgerSnapshot()?.rrUnitRatio)

        // 5) Detected contact starts a new window. A replayed WRIST_OFF must not interrupt it.
        feedHr(140)
        priv(
            "handleFrame",
            arrayOf(ByteArray::class.java, Boolean::class.java),
            arrayOf(wristOffFrame, true),
        )
        feedHr(161)
        client.awaitDiagnosticWrites()
        val afterComplete = ledger.all().single()
        assertEquals(1.0, afterComplete.rrUnitRatio!!, 0.005)
        assertEquals(RrUnitVerdict.MS_1000, afterComplete.rrUnitVerdict)
        assertEquals(300_000L, afterComplete.rrWindowMs)
        assertEquals(300, afterComplete.rrBeatCount)

        // Disconnect clears pending clock tracker state cleanly.
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        client.awaitDiagnosticWrites()
        assertNull(client.assembly.lastClockOffsetMeasurement())
    }
}
