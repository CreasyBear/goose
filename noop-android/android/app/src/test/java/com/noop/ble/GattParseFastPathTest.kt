package com.noop.ble

import com.noop.protocol.DeviceFamily
import com.noop.protocol.PacketType
import com.noop.protocol.PuffinPacketType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [canSkipGattParseForHistoricalOffload] leaves out `Framing.parseFrame` on the link's thread for the history records of a sync alone.
 * Everything live, and everything while something watches the frames, is parsed as before.
 */
class GattParseFastPathTest {
    @Test
    fun gattParseFastPathSkipsOnlyRoutineOffloadHistoricalDataFrames() {
        val histFrame = SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 62)
        assertTrue(
            "Routine offload HISTORICAL_DATA (47) should bypass goose-ble-gatt parseFrame",
            canSkipGattParseForHistoricalOffload(
                offloadFrame = true,
                rawType = PacketType.HISTORICAL_DATA.rawValue,
                connectedFamily = DeviceFamily.WHOOP5,
                frame = histFrame,
                captureActive = false,
                unbondedProbeAwaitingReply = false,
                ecgProbeListening = false,
                ecgStopPending = false,
                connectionTestActive = false,
            ),
        )
        // Non-offload HISTORICAL_DATA must stay on normal path
        assertFalse(
            canSkipGattParseForHistoricalOffload(
                offloadFrame = false,
                rawType = PacketType.HISTORICAL_DATA.rawValue,
                connectedFamily = DeviceFamily.WHOOP5,
                frame = histFrame,
                captureActive = false,
                unbondedProbeAwaitingReply = false,
                ecgProbeListening = false,
                ecgStopPending = false,
                connectionTestActive = false,
            ),
        )
        // Live/control packet types must NEVER skip Framing.parseFrame
        for (nonHist in listOf(
            PacketType.EVENT.rawValue,
            PacketType.METADATA.rawValue,
            PuffinPacketType.PUFFIN_METADATA,
            PacketType.COMMAND_RESPONSE.rawValue,
            PuffinPacketType.PUFFIN_COMMAND_RESPONSE,
            PacketType.REALTIME_DATA.rawValue,
            PacketType.CONSOLE_LOGS.rawValue,
        )) {
            assertFalse(
                "Type $nonHist must remain on full Framing.parseFrame path",
                canSkipGattParseForHistoricalOffload(
                    offloadFrame = true,
                    rawType = nonHist,
                    connectedFamily = DeviceFamily.WHOOP5,
                    frame = histFrame,
                    captureActive = false,
                    unbondedProbeAwaitingReply = false,
                    ecgProbeListening = false,
                    ecgStopPending = false,
                    connectionTestActive = false,
                ),
            )
        }
        // Active capture / probe / connection test mode falls back to normal path
        assertFalse(
            canSkipGattParseForHistoricalOffload(
                offloadFrame = true,
                rawType = PacketType.HISTORICAL_DATA.rawValue,
                connectedFamily = DeviceFamily.WHOOP5,
                frame = histFrame,
                captureActive = true,
                unbondedProbeAwaitingReply = false,
                ecgProbeListening = false,
                ecgStopPending = false,
                connectionTestActive = false,
            ),
        )
        assertFalse(
            canSkipGattParseForHistoricalOffload(
                offloadFrame = true,
                rawType = PacketType.HISTORICAL_DATA.rawValue,
                connectedFamily = DeviceFamily.WHOOP5,
                frame = histFrame,
                captureActive = false,
                unbondedProbeAwaitingReply = false,
                ecgProbeListening = false,
                ecgStopPending = false,
                connectionTestActive = true,
            ),
        )
    }
}
