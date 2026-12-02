package com.noop.ble

import com.noop.protocol.Crc
import com.noop.protocol.DataRangeReply
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins T1-3 (`CONSOLE_LOGS` client-side decode/mirror gate) and T1-4 (`GET_DATA_RANGE` raw hex dump
 * gate) pure policies and `Framing.parseFrame(..., decodeConsoleText = false)`.
 */
class ConsoleAndDataRangeGateTest {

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

    /** H1 regression guard: `decoder.testCentre.anyActive()` must only be evaluated for `CONSOLE_LOGS`
     *  frames in `onInbound()` (never on every inbound BLE frame) and must not be re-queried inside
     *  the `"CONSOLE_LOGS"` arm of `handleFrameTimed()`. */
    @Test
    fun whoopFrameDecoderGatesAnyActiveStrictlyToConsoleLogs() {
        var root = java.io.File(System.getProperty("user.dir") ?: ".").canonicalFile
        var src: String? = null
        repeat(4) {
            val f = java.io.File(root, "android/app/src/main/java/com/noop/ble/WhoopFrameDecoder.kt")
            if (f.isFile) src = f.readText()
            root = root.parentFile ?: root
        }
        val text = checkNotNull(src) { "WhoopFrameDecoder.kt not found" }
        assertTrue(
            "onInbound must short-circuit shouldMirrorConsoleLogs behind isConsoleLog (H1)",
            text.contains("val isConsoleLog = rawType == com.noop.protocol.PacketType.CONSOLE_LOGS.rawValue") &&
                text.contains("val mirrorConsoleLogs = isConsoleLog && shouldMirrorConsoleLogs("),
        )
        val consoleStart = text.indexOf("\"CONSOLE_LOGS\" -> {")
        assertTrue("CONSOLE_LOGS branch must exist", consoleStart > 0)
        val eventStart = text.indexOf("\"EVENT\" -> {", consoleStart)
        assertTrue("EVENT branch must follow CONSOLE_LOGS", eventStart > consoleStart)
        val consoleCode = text.substring(consoleStart, eventStart).lines()
            .filterNot { it.trim().startsWith("//") }
            .joinToString("\n")
        assertFalse(
            "handleFrameTimed CONSOLE_LOGS branch must not re-scan testCentre.anyActive() (H1)",
            consoleCode.contains("anyActive(") || consoleCode.contains("shouldMirrorConsoleLogs("),
        )
    }
}
