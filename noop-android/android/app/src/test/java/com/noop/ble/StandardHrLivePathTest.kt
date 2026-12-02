package com.noop.ble

import android.os.Looper
import android.app.Application
import com.noop.protocol.DeviceFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Pins [WhoopBleClient]'s live 0x2A37 handling to the shared parser: truncations change nothing, and the
 *  R-R unit follows the family (WHOOP 5 milliseconds as sent, others 1/1024 s converted). Synthetic bytes only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StandardHrLivePathTest {

    private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    private fun client(family: DeviceFamily): WhoopBleClient {
        val c = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        BleTestAccess.setField(c, "connectedFamily", family)
        return c
    }

    private fun feed(c: WhoopBleClient, h: String) =
        BleTestAccess.invokeMethod(c, "parseStandardHr", arrayOf(ByteArray::class.java, Long::class.javaPrimitiveType!!), hex(h), 1_750_000_000_997L)

    @Test
    fun truncatedPayloadsLeaveStateUntouched() {
        for (h in listOf("18 41 FF", "10 3C 00 04 05", "01 40")) {
            val c = client(DeviceFamily.WHOOP4)
            feed(c, h)
            assertNull(h, c.state.value.heartRate)
            assertEquals(h, emptyList<Int>(), c.state.value.rrRecent)
        }
    }

    @Test
    fun whoop5KeepsMillisecondsOthersConvertTicks() {
        // One R-R of raw 1200: WHOOP 5 sends milliseconds (1200); a spec device sends 1/1024 s (1172 ms).
        val w5 = client(DeviceFamily.WHOOP5)
        feed(w5, "10 3C B0 04")
        assertEquals(60, w5.state.value.heartRate)
        assertEquals(listOf(1200), w5.state.value.rrRecent)

        val w4 = client(DeviceFamily.WHOOP4)
        feed(w4, "10 3C B0 04")
        assertEquals(60, w4.state.value.heartRate)
        assertEquals(listOf(1172), w4.state.value.rrRecent)
    }
}
