package com.noop.ble

import android.os.Looper
import android.app.Application
import com.noop.core.HeartArrival
import com.noop.protocol.DeviceFamily
import com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED
import com.noop.protocol.StandardHrContact.SUPPORTED_NOT_DETECTED
import com.noop.protocol.StandardHrContact.UNSUPPORTED
import org.junit.Assert.assertEquals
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
            val seen = arrivalsOf(c)
            feed(c, h)
            assertEquals(h, emptyList<HeartArrival>(), seen)
        }
    }

    @Test
    fun whoop5KeepsMillisecondsOthersConvertTicks() {
        // One R-R of raw 1200: WHOOP 5 sends milliseconds (1200); a spec device sends 1/1024 s (1172 ms).
        for ((family, ms) in listOf(DeviceFamily.WHOOP5 to 1200, DeviceFamily.WHOOP4 to 1172)) {
            val c = client(family)
            val seen = arrivalsOf(c)
            feed(c, "10 3C B0 04")
            assertEquals("$family", 60, seen.single().bpm)
            assertEquals("$family", listOf(ms), seen.single().rr)
        }
    }

    @Test
    fun theSameNumberAgainIsAReadingOfItsOwn() {
        val c = client(DeviceFamily.WHOOP5)
        val seen = arrivalsOf(c)
        repeat(3) { feed(c, "10 3C B0 04") }
        assertEquals(listOf(60, 60, 60), seen.map { it.bpm })
    }

    @Test
    fun aReadingCarriesTheWordAboutSkinAndNobodyJudgesIt() {
        val c = client(DeviceFamily.WHOOP5)
        val seen = arrivalsOf(c)
        feed(c, "16 3C B0 04")   // contact supported and detected
        feed(c, "14 48 B0 04")   // supported, not detected
        feed(c, "10 48 B0 04")   // cannot tell
        assertEquals(listOf(SUPPORTED_DETECTED, SUPPORTED_NOT_DETECTED, UNSUPPORTED), seen.map { it.contact })
        assertEquals("only WRIST_OFF takes the strap off the wrist", listOf(true, true, true), seen.map { it.worn })
        assertEquals("the core is asked with it", UNSUPPORTED, c.keptHeart()?.contact)
    }
}
