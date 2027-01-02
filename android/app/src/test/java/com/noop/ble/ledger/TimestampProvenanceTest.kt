package com.noop.ble.ledger

import android.os.Looper
import android.app.Application
import com.noop.ble.WhoopBleClient
import com.noop.ble.lastLiveBiometricObservation
import com.noop.protocol.DeviceFamily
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
import org.robolectric.annotation.LooperMode

/**
 * Tests for [TsSource], [TimestampProvenance], [LiveProvenanceRing], and [WhoopBleClient]'s
 * live HR/R-R `PHONE_LIVE_RX` millisecond tagging (issues #92-#94).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class TimestampProvenanceTest {

    @Test
    fun tsSourceWireTagsRoundTrip() {
        assertEquals(TsSource.STRAP_HISTORY, TsSource.fromWireTag("strap_history"))
        assertEquals(TsSource.PHONE_LIVE_RX, TsSource.fromWireTag("phone_live_rx"))
        assertEquals(TsSource.WHOOP_CSV_IMPORT, TsSource.fromWireTag("whoop_csv_import"))
        assertEquals(TsSource.PHONE_LIVE_RX, TsSource.fromWireTag("PHONE_LIVE_RX"))
        assertNull(TsSource.fromWireTag("unknown_source"))
        assertNull(TsSource.fromWireTag(null))
    }

    @Test
    fun liveStandardHrPreservesMillisecondPhoneRxTimestampAndSource() {
        val rxMs = 1_800_000_123_456L
        val obs = TimestampProvenance.tagLiveStandardHr(
            hrBpm = 62,
            rrIntervalsMs = listOf(968, 974),
            rrRawTicks = listOf(968, 974),
            phoneRxAtMs = rxMs,
        )
        assertEquals(TsSource.PHONE_LIVE_RX, obs.tsSource)
        assertEquals(rxMs, obs.phoneRxAtMs)
        assertEquals(1_800_000_123L, obs.derivedEpochSec)
        assertEquals(456, obs.phoneRxSubsecMs)
        assertNull(obs.strapTimestampSec)
        assertEquals(TimestampProvenance.CHANNEL_STD_HR_2A37, obs.channel)
        assertTrue(TimestampProvenance.validate(obs).valid)
    }

    @Test
    fun provenanceValidationRejectsInvalidInputsWithExplicitReasonCodes() {
        val missingRx = LiveBiometricObservation(
            hrBpm = 60,
            rrIntervalsMs = listOf(1000),
            rrRawTicks = listOf(1000),
            tsSource = TsSource.PHONE_LIVE_RX,
            phoneRxAtMs = 0L,
        )
        assertEquals(ProvenanceReason.MISSING_PHONE_RX_MS, TimestampProvenance.validate(missingRx).reason)

        val historyWithoutStrapTs = LiveBiometricObservation(
            hrBpm = 60,
            rrIntervalsMs = listOf(1000),
            rrRawTicks = listOf(1000),
            tsSource = TsSource.STRAP_HISTORY,
            phoneRxAtMs = 1_800_000_000_000L,
            strapTimestampSec = null,
        )
        assertEquals(
            ProvenanceReason.MISSING_STRAP_TS_FOR_HISTORY,
            TimestampProvenance.validate(historyWithoutStrapTs).reason,
        )

        val emptyPayload = TimestampProvenance.tagLiveStandardHr(
            hrBpm = 0, // implausible -> filtered to null
            rrIntervalsMs = emptyList(),
            rrRawTicks = emptyList(),
            phoneRxAtMs = 1_800_000_000_500L,
        )
        assertFalse(TimestampProvenance.validate(emptyPayload).valid)
        assertEquals(ProvenanceReason.NO_BIOMETRIC_PAYLOAD, TimestampProvenance.validate(emptyPayload).reason)

        val badRr = TimestampProvenance.tagStrapHistory(
            hrBpm = 65,
            rrIntervalsMs = listOf(50), // implausible < 200ms
            strapTimestampSec = 1_800_000_000L,
            phoneRxAtMs = 1_800_000_010_000L,
        )
        assertEquals(ProvenanceReason.INVALID_RR_VALUE, TimestampProvenance.validate(badRr).reason)

        val csvObs = TimestampProvenance.tagWhoopCsvImport(
            hrBpm = 58,
            rrIntervalsMs = emptyList(),
            recordTimestampSec = 1_790_000_000L,
            importedAtMs = 1_800_000_000_789L,
        )
        assertEquals(TsSource.WHOOP_CSV_IMPORT, csvObs.tsSource)
        assertTrue(TimestampProvenance.validate(csvObs).valid)
    }

    @Test
    fun whoopBleClientTagsLiveStandardHrWithPhoneLiveRxAndMsTimestamp() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        com.noop.ble.BleTestAccess.setField(client, "connectedFamily", DeviceFamily.WHOOP5)

        // 0x10 = 8-bit HR + R-R present, HR=60 (0x3C), R-R=1000 (0xE8 0x03)
        val recvMs = 1_790_000_000_997L
        com.noop.ble.BleTestAccess.invokeMethod(
            client, "parseStandardHr", arrayOf(ByteArray::class.java, Long::class.javaPrimitiveType!!),
            byteArrayOf(0x10, 0x3C, 0xE8.toByte(), 0x03), recvMs,
        )

        val obs = client.assembly.lastLiveBiometricObservation()
        assertNotNull(obs)
        assertEquals(TsSource.PHONE_LIVE_RX, obs!!.tsSource)
        assertEquals(60, obs.hrBpm)
        assertEquals(listOf(1000), obs.rrIntervalsMs)
        assertEquals(listOf(1000), obs.rrRawTicks)
        assertEquals(recvMs, obs.phoneRxAtMs)
        assertTrue(TimestampProvenance.validate(obs).valid)
    }
}
