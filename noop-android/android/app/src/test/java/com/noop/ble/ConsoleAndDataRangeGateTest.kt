package com.noop.ble

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.os.Handler
import android.os.Looper
import com.noop.ble.gatt.GattOps
import com.noop.prefs.NoopPrefs
import com.noop.protocol.Crc
import com.noop.protocol.DataRangeReply
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.testcentre.TestCentre
import com.noop.testcentre.TestDomain
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

/**
 * Pins T1-3 (`CONSOLE_LOGS` client-side decode/mirror gate) and T1-4 (`GET_DATA_RANGE` raw hex dump
 * gate) pure policies and inbound `WhoopFrameDecoder.onInbound` routing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ConsoleAndDataRangeGateTest {
    private var linkClient: WhoopBleClient? = null

    @org.junit.After fun shutdown() { linkClient?.shutdown() }

    private fun sealWhoop5ConsoleFrame(text: String): ByteArray {
        val payload = text.toByteArray(Charsets.UTF_8)
        val frame = ByteArray(21 + payload.size + 4)
        frame[0] = 0xAA.toByte()
        frame[1] = 0x01
        val declLen = frame.size - 8
        frame[2] = (declLen and 0xFF).toByte()
        frame[3] = ((declLen shr 8) and 0xFF).toByte()
        val headerCrc = Crc.crc16Modbus(frame, 0, 6)
        frame[6] = (headerCrc and 0xFF).toByte()
        frame[7] = ((headerCrc shr 8) and 0xFF).toByte()
        frame[8] = 50.toByte() // CONSOLE_LOGS
        System.arraycopy(payload, 0, frame, 21, payload.size)
        val crc = Crc.crc32(frame, 8, frame.size - 4)
        val off = frame.size - 4
        frame[off] = (crc and 0xFF).toByte()
        frame[off + 1] = ((crc shr 8) and 0xFF).toByte()
        frame[off + 2] = ((crc shr 16) and 0xFF).toByte()
        frame[off + 3] = ((crc shr 24) and 0xFF).toByte()
        return frame
    }

    @Test
    fun consoleLogsMirrorGateOffInNormalDailyWearAndOnForAnyDiagnosticSink() {
        assertFalse(shouldMirrorConsoleLogs(debugLogcat = false, captureLogActive = false, testCentreActive = false))
        assertTrue(shouldMirrorConsoleLogs(debugLogcat = true, captureLogActive = false, testCentreActive = false))
        assertTrue(shouldMirrorConsoleLogs(debugLogcat = false, captureLogActive = true, testCentreActive = false))
        assertTrue(shouldMirrorConsoleLogs(debugLogcat = false, captureLogActive = false, testCentreActive = true))
    }

    @Test
    fun framingSkipsUtf8ConsoleDecodeWhenDisabledWhilePreservingIntegrityAndTypeName() {
        val frame = sealWhoop5ConsoleFrame("BLE: PullStats: Data: 42")

        val skipped = Framing.parseFrame(frame, DeviceFamily.WHOOP5, decodeConsoleText = false)
        assertTrue(skipped.ok)
        assertEquals("CONSOLE_LOGS", skipped.typeName)
        assertNull("UTF-8 decode must be skipped when decodeConsoleText=false", skipped.parsed["log"])

        val decoded = Framing.parseFrame(frame, DeviceFamily.WHOOP5, decodeConsoleText = true)
        assertTrue(decoded.ok)
        assertEquals("CONSOLE_LOGS", decoded.typeName)
        assertEquals("BLE: PullStats: Data: 42", decoded.parsed["log"])
    }

    @Test
    fun dataRangeRawDumpSkippedForRoutineRepliesAndAlwaysKeptForAnomalies() {
        val validClock = DataRangeReply.RangeClock(
            seconds = 1_800_000_000L,
            rawFraction = 0L,
            validity = DataRangeReply.ClockValidity.VALID,
        )
        val pending = DataRangeReply.Result.Pending(length = 17, originSeq = 1)
        val structured = DataRangeReply.Result.Structured(
            revision = 1,
            originSeq = 1,
            boundaryPage = 0L,
            readPage = 500L,
            writePage = 500L,
            trimPage = 500L,
            wrapState = 0L,
            capacityPages = 1024L,
            recordEstimate = 0L,
            derivedWord = 0L,
            clocks = listOf(validClock, validClock, validClock, validClock),
            backlogPages = 0L,
            ringFault = null,
            estimatedBacklogMinutes = 0L,
            estimateBasis = DataRangeReply.EstimateBasis.RECORD_ESTIMATE,
            padBytes = 2,
        )
        val failed = DataRangeReply.Result.Failed(
            reason = DataRangeReply.FailureReason.RESULT_FAILURE,
            resultCode = 0,
            originSeq = 1,
        )
        val heuristic = DataRangeReply.Result.HeuristicFallback(
            reason = DataRangeReply.FallbackReason.UNKNOWN_REVISION,
            revision = 2,
            originSeq = 1,
            bodyLength = 69,
            newestUnix = 1_800_000_000L,
            oldestUnix = 1_800_000_000L,
        )
        val malformed = DataRangeReply.Result.Malformed(
            reason = DataRangeReply.MalformedReason.INTEGRITY,
            length = 80,
        )

        // Normal daily wear: routine Pending & Structured never dump raw hex.
        assertFalse(shouldDumpDataRangeRawFrame(pending, debugLogcat = false, captureLogActive = false, testCentreActive = false))
        assertFalse(shouldDumpDataRangeRawFrame(structured, debugLogcat = false, captureLogActive = false, testCentreActive = false))

        // Anomalies ALWAYS dump raw hex, even in normal daily wear.
        assertTrue(shouldDumpDataRangeRawFrame(failed, debugLogcat = false, captureLogActive = false, testCentreActive = false))
        assertTrue(shouldDumpDataRangeRawFrame(heuristic, debugLogcat = false, captureLogActive = false, testCentreActive = false))
        assertTrue(shouldDumpDataRangeRawFrame(malformed, debugLogcat = false, captureLogActive = false, testCentreActive = false))

        // Diagnostic / Test Centre / Capture modes still dump routine replies.
        assertTrue(shouldDumpDataRangeRawFrame(pending, debugLogcat = true, captureLogActive = false, testCentreActive = false))
        assertTrue(shouldDumpDataRangeRawFrame(structured, debugLogcat = false, captureLogActive = true, testCentreActive = false))
        assertTrue(shouldDumpDataRangeRawFrame(structured, debugLogcat = false, captureLogActive = false, testCentreActive = true))
    }

    private class CallbackGattOps(
        private val gatt: BluetoothGatt,
        private val callback: BluetoothGattCallback,
    ) : GattOps {
        private val handler = Handler(Looper.getMainLooper())

        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean =
            handler.post { callback.onCharacteristicWrite(gatt, ch, BluetoothGatt.GATT_SUCCESS) }
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean =
            handler.post { callback.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS) }
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int): Boolean =
            handler.post { callback.onMtuChanged(gatt, mtu, BluetoothGatt.GATT_SUCCESS) }
        override fun readRemoteRssiCompat(): Boolean =
            handler.post { callback.onReadRemoteRssi(gatt, -55, BluetoothGatt.GATT_SUCCESS) }
        override fun discoverServicesCompat(): Boolean {
            gatt.discoverServices()
            return handler.post { callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS) }
        }
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }

    @Test
    fun whoopFrameDecoderGatesAnyActiveStrictlyToConsoleLogs() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        val testCentre = TestCentre.from(ctx)
        for (d in TestDomain.values()) testCentre.deactivate(d)

        val client = WhoopBleClient(
            ctx,
            SyntheticStrapHistory.inMemoryWhoopRepository(),
            deviceId = "synthetic-console-gate",
            bleLooper = Looper.getMainLooper(),
            writerAdmission = com.noop.ProcessWriterAdmission(),
        ).also { linkClient = it }
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:50")
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        client.assembly.connectToDevice(device, autoConnect = false, alreadyAuthorised = true)
        val gatt = checkNotNull(client.assembly.link.gatt)
        val callback = shadowOf(gatt).gattCallback
        val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        val whoop5Svc = BluetoothGattService(WHOOP5_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        whoop5Svc.addCharacteristic(BluetoothGattCharacteristic(WHOOP5_CMD_WRITE_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0))
        lateinit var respChar: BluetoothGattCharacteristic
        for (u in WHOOP5_NOTIFY_CHARS) {
            val ch = BluetoothGattCharacteristic(u, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            ch.addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
            whoop5Svc.addCharacteristic(ch)
            if (u == SyntheticStrap.WHOOP5_RESPONSE_CHAR) respChar = ch
        }
        val hrSvc = BluetoothGattService(HEART_RATE_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val hrChar = BluetoothGattCharacteristic(HEART_RATE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
            addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
        }
        hrSvc.addCharacteristic(hrChar)
        shadowOf(gatt).addDiscoverableService(whoop5Svc)
        shadowOf(gatt).addDiscoverableService(hrSvc)

        client.assembly.link.gattOps = CallbackGattOps(gatt, callback)
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        callback.onMtuChanged(gatt, GATT_MTU, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertTrue(client.assembly.link.connectHandshakeDone)
        assertFalse(client.assembly.commands.writeInFlight)
        assertTrue(client.state.value.connected)
        assertTrue(client.state.value.bonded)
        assertTrue(client.state.value.encryptedBond)
        assertTrue(client.state.value.linkEstablished)
        val framesBefore = client.assembly.decoder.inboundFrames
        val consoleBefore = client.assembly.decoder.consoleLogPacketsThisLink

        // 1. Positive: enable console visibility via Test Centre Connection and deliver a CONSOLE_LOGS notification.
        testCentre.activate(TestDomain.CONNECTION)
        val visibleMessage = "BLE: PullStats: VisibleConsole42"
        callback.onCharacteristicChanged(gatt, respChar, sealWhoop5ConsoleFrame(visibleMessage))
        assertTrue(
            "Enabled console route must emit bounded console event",
            client.exportLogLines().any { it.contains(visibleMessage) },
        )
        assertEquals(framesBefore + 1, client.assembly.decoder.inboundFrames)

        // 2. Negative control: disable console visibility; the identical frame shape emits zero active console text,
        //    while a regular 0x2A37 heart-rate sensor frame still decodes and updates live HR.
        for (d in TestDomain.values()) testCentre.deactivate(d)
        val hiddenMessage = "BLE: PullStats: SuppressedConsole99"
        callback.onCharacteristicChanged(gatt, respChar, sealWhoop5ConsoleFrame(hiddenMessage))
        assertEquals(consoleBefore + 2, client.assembly.decoder.consoleLogPacketsThisLink)
        assertFalse(
            "Disabled console visibility must emit no active console text",
            client.exportLogLines().any { it.contains(hiddenMessage) },
        )

        val hrFrame = byteArrayOf(0x16, 64, 0xE8.toByte(), 0x03) // 64 bpm, 1000/1024s R-R
        callback.onCharacteristicChanged(gatt, hrChar, hrFrame)
        assertEquals(64, client.keptHeart()?.bpm)
        assertTrue(client.state.value.rr.isNotEmpty())
        assertEquals(framesBefore + 3, client.assembly.decoder.inboundFrames)
    }
}
