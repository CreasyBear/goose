package com.noop.ble

import com.noop.ble.link.LinkInput

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import com.noop.ble.ledger.InMemoryFirmwareCapabilityStore
import com.noop.ble.ledger.InMemoryLinkLedger
import com.noop.protocol.BackfillCaptureJsonl
import com.noop.protocol.BackfillCaptureRecord
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.HelloDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import java.io.StringWriter
import java.util.concurrent.TimeUnit

/**
 * No sink ever receives the identity blocks of a WHOOP 5/MG GET_HELLO (145) reply.
 *
 * Synthetic sentinels are planted where the serial (body 14), an address (body 25) and the session token
 * (body 49) sit, the reply is driven through the real [WhoopBleClient] notification path with the
 * Connection diagnostic on and a raw capture open, and every place bytes can leave the app is searched for
 * them, as text and as hex: the strap log, the parsed frame, the link ledger and its export, the
 * capability export, and the raw capture file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HelloSinkPrivacyTest {

    private val serial = "5AM1234567"
    private val address = byteArrayOf(0x1A, 0x2B, 0x3C, 0x4D, 0x5E, 0x6F)
    private val token = "SESSIONTOKEN"
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private val sentinels = listOf(serial, token, hex(serial.toByteArray()), hex(token.toByteArray()), hex(address),
        hex(serial.toByteArray()).uppercase(), hex(address).uppercase(), "1A:2B:3C:4D:5E:6F")

    private fun body(length: Int, revision: Int = 1): ByteArray = ByteArray(length).also { b ->
        b[0] = revision.toByte()
        b[1] = 0x52; b[2] = 0x03                           // battery tenths
        serial.toByteArray().copyInto(b, 14)
        address.copyInto(b, 25)
        token.toByteArray().copyInto(b, 49)
        b[91] = 50; b[92] = 41; b[93] = 1                  // firmware 50.41.1
        b[94] = 7
    }

    /** `AA 01 declLen(2) 00 01 crc16(2) [36 seq 145 echo result body] crc32`, no padding. */
    private fun reply(body: ByteArray, result: Int): ByteArray {
        val inner = byteArrayOf(36, 3, 145.toByte(), 4, result.toByte()) + body
        val declLen = inner.size + 4
        val head = byteArrayOf(0xAA.toByte(), 1, (declLen and 0xFF).toByte(), (declLen shr 8).toByte(), 0, 1)
        val c16 = Crc.crc16Modbus(head)
        val c32 = Crc.crc32(inner)
        return head + byteArrayOf((c16 and 0xFF).toByte(), (c16 ushr 8).toByte()) + inner +
            ByteArray(4) { ((c32 shr (8 * it)) and 0xFF).toByte() }
    }

    private fun assertClean(where: String, text: String) {
        for (s in sentinels) assertFalse("$where carries identity sentinel '$s':\n$text", text.contains(s))
    }

    private fun field(client: WhoopBleClient, name: String) =
        BleTestAccess.getField<Any?>(client, name)

    private fun set(client: WhoopBleClient, name: String, value: Any?) =
        BleTestAccess.setField(client, name, value)

    private class Driven(val log: String, val capture: String, val ledgerJson: String, val capabilityJson: String,
                         val client: WhoopBleClient, val ledger: InMemoryLinkLedger)

    /** Drive [frames] through the client's own notification callback, then close the link. */
    private fun drive(vararg frames: ByteArray): Driven {
        val ctx = RuntimeEnvironment.getApplication()
        com.noop.prefs.NoopPrefs.of(ctx).edit().clear().commit()
        val tc = com.noop.testcentre.TestCentre.from(ctx)
        tc.activate(com.noop.testcentre.TestDomain.CONNECTION)   // the diagnostic that used to run the identity probe
        try {
            val client = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
            val ledger = InMemoryLinkLedger()
            val caps = InMemoryFirmwareCapabilityStore(ledger)
            client.diagnosticLinkLedger = ledger
            client.firmwareCapabilityStore = caps
            val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
            BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
                .set(gatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"))
            val resp = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
            set(client, "gatt", gatt)
            set(client, "gattOps", SyntheticStrapGattOps(SyntheticStrap(), gatt, callback, mapOf(resp.uuid to resp)))
            client.linkEvent(LinkInput.DirectConnect(false))
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            set(client, "connectedFamily", DeviceFamily.WHOOP5)
            set(client, "reassembler", com.noop.protocol.Reassembler(DeviceFamily.WHOOP5))
            // An open raw capture, as the opt-in backfill capture leaves it.
            val captured = StringWriter()
            set(client, "captureWriter", java.io.BufferedWriter(captured))

            set(client, "batchStartedAtMs", android.os.SystemClock.elapsedRealtime())  // keep an accidental collector append observable
            for (f in frames) callback.onCharacteristicChanged(gatt, resp, f)
            assertTrue("raw hello must not enter the collector", (field(client, "liveBuffer") as Collection<*>).isEmpty())
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
            (field(client, "captureWriter") as java.io.BufferedWriter).flush()
            val live = client.activeLinkLedgerSnapshot().toString() + client.state.value.toString()
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
            client.awaitDiagnosticWrites()

            @Suppress("UNCHECKED_CAST")
            val log = synchronized(field(client, "logBuffer")!!) { (field(client, "logBuffer") as Collection<String>).joinToString("\n") }
            assertClean("live state", live)
            return Driven(log, captured.toString(), ledger.exportRedactedJson(), caps.exportRedactedJson(), client, ledger)
        } finally {
            tc.deactivate(com.noop.testcentre.TestDomain.CONNECTION)
        }
    }

    private fun assertNoSinkLeaks(d: Driven) {
        assertClean("strap log", d.log)
        assertClean("raw capture", d.capture)
        assertClean("ledger export", d.ledgerJson)
        assertClean("capability export", d.capabilityJson)
        assertClean("ledger rows", d.ledger.all().toString())
        assertFalse("no raw 145 frame dump (#900) in the log", d.log.contains("raw frame (#900"))
        assertFalse("the identity probe no longer runs on a 5/MG hello", d.log.contains("locate the strap serial"))
    }

    @Test
    fun `a decoded 107-byte hello publishes firmware and nothing from the identity blocks`() {
        val d = drive(reply(body(107), result = 1))
        assertNoSinkLeaks(d)
        val row = d.ledger.all().single()
        assertEquals("decoded", row.helloState)
        assertEquals("50.41.1.7", row.firmwareVersion)
        assertEquals("hello", row.fwSource)
        assertTrue("the capture still records that a hello arrived", d.capture.contains("bytes withheld"))
        assertTrue(d.capture.contains("\"hello_state\":\"decoded\""))
    }

    @Test
    fun `an unknown 109-byte hello keeps its length and bounded window and yields no firmware`() {
        val d = drive(reply(body(109), result = 1))
        assertNoSinkLeaks(d)
        val row = d.ledger.all().single()
        assertEquals("unknown_shape", row.helloState)
        assertEquals(109, row.helloShapeBytes)
        assertEquals(hex(body(109).copyOfRange(0, 14)), row.helloHexWindow)
        assertNull("an unknown shape never sets firmware", row.firmwareVersion)
        assertNull(d.client.state.value.strapFirmware)
        assertTrue("the gate line is logged, from the safe window", d.log.contains("fw gate: no version decoded — hello body len=109"))
    }

    @Test
    fun `a non-success hello never reaches the raw-frame dump, decodable or not`() {
        // FAILURE(0) and UNSUPPORTED(3) on bodies that still carry the identity blocks: the case the #900
        // dump would have written whole into a shareable log.
        for (result in intArrayOf(0, 3)) {
            for (len in intArrayOf(107, 109)) {
                val d = drive(reply(body(len), result))
                assertNoSinkLeaks(d)
                assertTrue("the result is still reported", d.log.contains("Command response: GET_HELLO(145)"))
            }
        }
    }

    @Test
    fun `a pending reply changes nothing and a later unknown cannot displace a decoded firmware`() {
        val pendingOnly = drive(reply(ByteArray(107).also { it[0] = 1 }, result = 2))
        assertNoSinkLeaks(pendingOnly)
        pendingOnly.ledger.all().single().let {
            assertEquals("pending", it.helloState)
            assertNull(it.firmwareVersion)
            assertNull("pending sets no shape", it.helloShapeBytes)
            assertNull(it.helloHexWindow)
        }
        assertFalse("pending logs no gate line", pendingOnly.log.contains("fw gate"))
        assertNull(pendingOnly.client.state.value.strapFirmware)

        // pending, then the final 107, then a stray 109 with a different plausible version.
        val later = body(109).also { it[92] = 99 }
        val d = drive(reply(ByteArray(107).also { it[0] = 3 }, result = 2), reply(body(107), result = 1), reply(later, result = 1))
        assertNoSinkLeaks(d)
        d.ledger.all().single().let {
            assertEquals("decoded is terminal for the link", "decoded", it.helloState)
            assertEquals(107, it.helloShapeBytes)
            assertEquals("50.41.1.7", it.firmwareVersion)
            assertNull(it.helloHexWindow)
        }
        assertEquals(1, d.capabilityJson.split("\"firmware_version\"").size - 1)
    }

    @Test
    fun `truncated and corrupt hello frames are rejected and leave no hello evidence`() {
        val good = reply(body(107), result = 1)
        val badCrc = good.copyOf().also { it[60] = (it[60] + 1).toByte() }
        val d = drive(badCrc)
        assertNoSinkLeaks(d)
        d.ledger.all().single().let {
            assertEquals("a damaged frame is not hello evidence", "none", it.helloState)
            assertNull(it.firmwareVersion)
            assertNull(it.helloShapeBytes)
        }
        assertNull(d.client.state.value.strapFirmware)
    }

    @Test
    fun `the capture record for a hello is cut before the identity blocks`() {
        for (len in intArrayOf(107, 109)) {
            val frame = reply(body(len), result = 1)
            val parsed = Framing.parseFrame(frame, DeviceFamily.WHOOP5)
            val line = BackfillCaptureJsonl.encode(
                BackfillCaptureRecord(
                    capturedAtMs = 1L, sessionId = "s", characteristic = "fd4b0003", typeName = parsed.typeName,
                    crcOk = parsed.crcOk, offload = false, size = frame.size, parsed = parsed.parsed,
                    hex = HelloDecoder.captureHex(frame), rejectReason = parsed.rejectReason,
                ),
            )
            assertClean("capture line", line)
            assertClean("parsed frame", parsed.parsed.toString())
        }
    }

    @Test
    fun `historical text export drops MG identity diagnostics but keeps safe command results`() {
        val legacy = listOf(
            """[12:00:00] HELLO(145) block len=109 runs: off=16 len=10 alnum "$serial"""",
            "[12:00:00]   raw frame (#900 — [seq][result] provenance): ${hex(reply(body(107), result = 0))}",
        )
        val safe = listOf(
            "[12:00:00] Command response: GET_HELLO(145) → FAILURE(0)",
            "[12:00:00]   raw frame (#900 — [seq][result] provenance): aa0174000001ffe124011a",
        )
        val filtered = com.noop.ui.LogExport.redactLegacyHelloLog((legacy + safe).joinToString("\n"))
        assertClean("exported text", filtered)
        assertEquals(safe, filtered.lines())
    }

    @Test
    fun `an export leaves out a whole hello that an earlier build captured`() {
        // What the capture writer used to record: the frame whole, and the serial as a parsed field.
        val frame = reply(body(107), result = 1)
        val parsed = Framing.parseFrame(frame, DeviceFamily.WHOOP5)
        val legacy = BackfillCaptureJsonl.encode(
            BackfillCaptureRecord(
                capturedAtMs = 1L, sessionId = "s", characteristic = "fd4b0003", typeName = "COMMAND_RESPONSE",
                crcOk = true, offload = false, size = frame.size,
                parsed = mapOf("resp_cmd" to "GET_HELLO(145)", "strap_serial" to serial), hex = hex(frame),
                rejectReason = parsed.rejectReason,
            ),
        )
        // A legacy parse without a command label can still carry the same wire-level hello.
        val legacyWithoutLabel = legacy.replace("\"resp_cmd\":\"GET_HELLO(145)\",", "")
        val sealed = BackfillCaptureJsonl.encode(
            BackfillCaptureRecord(
                capturedAtMs = 2L, sessionId = "s", characteristic = "fd4b0003", typeName = parsed.typeName,
                crcOk = parsed.crcOk, offload = false, size = frame.size, parsed = parsed.parsed,
                hex = HelloDecoder.captureHex(frame), rejectReason = parsed.rejectReason,
            ),
        )
        val other = """{"captured_at_ms":3,"type":"REALTIME_DATA","hex":"aa01"}"""
        assertTrue(com.noop.ui.LogExport.captureLineIsUnsealedHello(legacy))
        assertFalse(com.noop.ui.LogExport.captureLineIsUnsealedHello(sealed))
        assertFalse(com.noop.ui.LogExport.captureLineIsUnsealedHello(other))

        val exported = StringWriter()
        com.noop.ui.LogExport.copyCaptureLines(listOf(legacy, legacyWithoutLabel, sealed, other).joinToString("\n").reader().buffered(), exported)
        assertClean("exported capture", exported.toString())
        assertEquals(listOf(sealed, other), exported.toString().trim().lines())
    }
}
