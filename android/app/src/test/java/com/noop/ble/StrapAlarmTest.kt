package com.noop.ble

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.alarm.SmartAlarmStore
import com.noop.biohack.format.GooseStrapAlarm.Doubt
import com.noop.biohack.format.GooseStrapAlarm.State
import com.noop.ble.gatt.GattOps
import com.noop.ble.link.LinkInput
import com.noop.concierge.AndroidConciergeCommitSink
import com.noop.concierge.ConciergeCommand
import com.noop.core.CoreBle
import com.noop.prefs.NoopPrefs
import com.noop.protocol.CommandNumber
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.ui.AppViewModel
import com.noop.ui.ViewModelStoreRule
import com.noop.ui.answerStrapAlarm
import com.noop.ui.device.StrapAlarmQuestion
import com.noop.ui.device.alarmsLine
import com.noop.ui.device.strapAlarmShown
import com.noop.ui.device.strapBuzzLine
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.json.JSONObject
import org.robolectric.shadows.ShadowLooper

private const val STRAP = "AA:BB:CC:DD:EE:FF"
private const val OTHER_APPS_ALARM = 1_900_000_000L
private val ALARM_COMMANDS = 66..69

/** A strap that holds one alarm and does what an alarm command says. The app's own client, queue and frames write to it. */
private class AlarmStrap(private val family: DeviceFamily, var alarm: Long? = OTHER_APPS_ALARM) : GattOps {
    /** False: the link breaks before its answer comes. */
    var answers = true
    /** False: it answers, and changes nothing. */
    var obeys = true
    private val toAnswer = mutableListOf<Int>()

    /** The answers that are due, as a 4.0 sends them. */
    fun takeAnswers(): List<ByteArray> = toAnswer.toList().also { toAnswer.clear() }.map { command ->
        val epoch = alarm ?: 0L
        val body = if (command != CommandNumber.GET_ALARM_TIME.rawValue) byteArrayOf() else
            byteArrayOf(1, if (alarm == null) 0 else 1) + ByteArray(4) { (epoch shr (8 * it)).toByte() } + byteArrayOf(0, 0, 4, 0, 0x20)
        val inner = byteArrayOf(0x24, 0, command.toByte(), 0, 1) + body
        val length = 4 + inner.size
        val head = byteArrayOf(length.toByte(), 0)
        val crc = Crc.crc32(inner)
        byteArrayOf(0xAA.toByte()) + head + Crc.crc8(head).toByte() + inner + ByteArray(4) { (crc ushr (8 * it)).toByte() }
    }

    /** Every alarm command that left the phone: 66 set, 67 read, 68 ring now, 69 clear. */
    val commands = mutableListOf<Int>()

    /** Hears of each command as it leaves the phone, also of those that are not about the alarm. */
    var onCommand: (Int) -> Unit = {}

    override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
        val at = if (family == DeviceFamily.WHOOP5) 10 else 6
        val command = value.getOrNull(at)?.toInt()?.and(0xFF) ?: return true
        onCommand(command)
        if (command in ALARM_COMMANDS) {
            commands += command
            if (answers && family == DeviceFamily.WHOOP4) toAnswer += command
        }
        if (obeys) when (command) {
            // `[1][u32 seconds]` on a 4.0. The 5/MG's form has its own test; here it is enough that the alarm is another one.
            CommandNumber.SET_ALARM_TIME.rawValue ->
                alarm = if (family == DeviceFamily.WHOOP4) (0..3).sumOf { (value[8 + it].toLong() and 0xFF) shl (8 * it) } else -1L
            CommandNumber.DISABLE_ALARM.rawValue -> alarm = null
        }
        return true
    }
    override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
    override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
    override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
    override fun requestMtuCompat(mtu: Int) = true
    override fun readRemoteRssiCompat() = true
    override fun discoverServicesCompat() = true
    override fun requestConnectionPriorityCompat(priority: Int) = true
    override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
}

private fun get(c: WhoopBleClient, name: String) = BleTestAccess.getField<Any?>(c, name)
private fun set(c: WhoopBleClient, name: String, value: Any?) = BleTestAccess.setField(c, name, value)

/** Puts [strap] on the link, paired. What a connect sends comes after it, with [connect]. */
private fun WhoopBleClient.pair(strap: AlarmStrap, family: DeviceFamily, address: String = STRAP) {
    set(this, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
    set(this, "gattOps", strap)
    set(this, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
    set(this, "connectedFamily", family)
    set(this, "lastDevice", BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address))
    assembly.linkEvent(LinkInput.DirectConnect(false))
    assembly.linkEvent(LinkInput.GattConnected)
    assembly.linkEvent(LinkInput.OsBondState(true))
    assembly.linkEvent(LinkInput.EncryptedResult(true, protocolAcknowledged = true))
    // The strap's clock agrees with the phone's, so an alarm goes out at once and in the phone's time.
    assembly.commands.strapClock.askCore = { _, _, _, _ -> CoreBle.parseClockAnswer("""{"answer":"leave"}""") }
    @Suppress("UNCHECKED_CAST")
    val state = get(this, "_state") as MutableStateFlow<LiveState>
    state.value = state.value.copy(connected = true, bonded = true, encryptedBond = true)
}

/** The app's own commands at a connect: the whole handshake of a 4.0, and for a 5/MG its tail, where the alarm stood. */
private fun WhoopBleClient.connect(family: DeviceFamily) {
    if (family == DeviceFamily.WHOOP4) assembly.runConnectHandshake() else {
        assembly.readStrapClock()
        assembly.sendWaitingWishes()
    }
    pump(seconds = 20)   // past the four seconds after which a change goes out, and the ten a silent clock gets
}

/** Lets [seconds] pass, one by one, and every queued write go out. */
private fun WhoopBleClient.pump(seconds: Int = 0) {
    fun writesGoOut() {
        ShadowLooper.idleMainLooper()
        while (get(this, "gatt") != null && get(this, "writeInFlight") == true) {
            (get(this, "gattCallback") as BluetoothGattCallback).onCharacteristicWrite(
                get(this, "gatt") as BluetoothGatt, get(this, "expectedWrite") as BluetoothGattCharacteristic,
                BluetoothGatt.GATT_SUCCESS,
            )
            ShadowLooper.idleMainLooper()
        }
        val answers = (get(this, "gattOps") as? AlarmStrap)?.takeAnswers().orEmpty()
        if (answers.isEmpty() || get(this, "gatt") == null) return
        for (answer in answers) {
            (get(this, "gattCallback") as BluetoothGattCallback).onCharacteristicChanged(
                get(this, "gatt") as BluetoothGatt,
                BluetoothGattCharacteristic(CMD_NOTIFY_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0), answer,
            )
        }
        writesGoOut()
    }
    writesGoOut()
    repeat(seconds) {
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        Thread.sleep(5)   // the core's answer comes from another thread
        writesGoOut()
    }
    repeat(20) {
        Thread.sleep(5)
        writesGoOut()
    }
}

/** Twelve hours from now, so no test runs across it. */
private fun minuteFarFromNow(offset: Int = 0): Int = Calendar.getInstance().run {
    (get(Calendar.HOUR_OF_DAY) * 60 + get(Calendar.MINUTE) + 720 + offset) % 1_440
}

/** Stands in for the core: it has one answer ready for each thing the phone says, and keeps what it was told. */
private class ScriptedCore(vararg script: Pair<String, JSONObject.() -> Unit>) : (JSONObject) -> JSONObject? {
    val told = mutableListOf<JSONObject>()
    var script = script.toList()

    override fun invoke(told: JSONObject): JSONObject? {
        this.told += JSONObject(told.toString())
        val answer = JSONObject().put("step", "wait").put("state", "working").put("isTriedAgain", false)
            .put("alarm", JSONObject().put("note", this.told.size))
        script.firstOrNull { it.first == told.getString("say") }?.let { next -> script = script - next; next.second(answer) }
        return answer
    }

    val said: List<String> get() = told.map { it.getString("say") }
}

private fun step(name: String, sec: Long? = null): JSONObject.() -> Unit = { put("step", name); sec?.let { put("stepSec", it) } }

private fun state(name: String, vararg more: Pair<String, Any>): JSONObject.() -> Unit = { put("state", name); more.forEach { put(it.first, it.second) } }

/** What the phone does with the word of the core. The rule itself is tested where it stands: `StrapAlarmTests.swift`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StrapAlarmTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val note = "strap.alarm.${STRAP.lowercase()}"
    private val alarmSec = 1_900_000_600L

    private fun app(core: (JSONObject) -> JSONObject?) = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper()).also {
        it.assembly.commands.strapAlarm.askCore = core
        it.assembly.commands.strapAlarm.inOrder = Dispatchers.Unconfined
    }

    private fun shown(said: StrapAlarmSaid?) = strapAlarmShown(said, 1_890_000_000L, ZoneOffset.UTC, LocalDate.of(2029, 11, 22))

    private fun shown(c: WhoopBleClient) = shown(c.strapAlarmSaid.value)

    @Test fun eachStepIsCarriedOutAndItsNoteIsOnTheDiskFirst() {
        NoopPrefs.setSmartAlarmEnabled(ctx, true)
        val core = ScriptedCore(
            "linked" to step("readClock"), "clock" to step("readAlarm"), "held" to step("setAlarm", alarmSec), "sent" to step("readAlarm"),
            "held" to state("set", "stateSec" to alarmSec, "alarmSec" to alarmSec, "mayRingSec" to alarmSec),
        )
        val strap = AlarmStrap(DeviceFamily.WHOOP4, alarm = null)
        val c = app(core)
        c.pair(strap, DeviceFamily.WHOOP4)
        val onDisk = mutableListOf<String?>()
        strap.onCommand = { if (it == 66) onDisk += NoopPrefs.of(ctx).getString(note, null) }
        c.connect(DeviceFamily.WHOOP4)

        assertEquals(listOf("linked", "clock", "held", "sent", "held"), core.said)
        assertEquals("read, set, and read back", listOf(67, 66, 67), strap.commands)
        assertEquals(alarmSec, strap.alarm)
        assertEquals("the note of the answer that named the step", listOf<String?>("""{"note":3}"""), onDisk)
        assertEquals("each time the core gets its last note back", listOf(null, 1, 2, 3, 4), core.told.map { it.optJSONObject("alarm")?.getInt("note") })
        assertEquals("the body of the answer, as it came", "0100000000000000040020", core.told[2].getString("body"))
        assertEquals("It buzzes without the phone", shown(c).text.line)
        assertTrue(core.told.all { it.getBoolean("isReachable") && it.getString("kind") == "whoop4" })
        assertTrue("the clocks agree", kotlin.math.abs(core.told[1].getLong("strapClock") - core.told[1].getLong("now")) <= 1)
    }

    @Test fun withoutTheCoreNothingIsSentAndThePageSaysSo() {
        NoopPrefs.setSmartAlarmEnabled(ctx, true)
        val strap = AlarmStrap(DeviceFamily.WHOOP4)
        val c = app { null }
        c.pair(strap, DeviceFamily.WHOOP4)
        c.connect(DeviceFamily.WHOOP4)
        c.strapAlarmTapped(StrapWake.OWN)
        c.pump()
        assertEquals(emptyList<Int>(), strap.commands)
        assertEquals("not off, on no page", listOf("• Not known", "Strap · • Not known"), listOf(shown(c).value, alarmsLine(null, shown(c))))
        for (command in listOf(CommandNumber.SET_ALARM_TIME, CommandNumber.DISABLE_ALARM)) {
            assertFalse("${command.name} has one way out", c.send(command, byteArrayOf(1)))
        }
        assertEquals(OTHER_APPS_ALARM, strap.alarm)
    }

    /** The user changes the alarm while the command from before still waits behind another write. */
    @Test fun aCommandFromBeforeATapDoesNotGoOutAnyMore() {
        val core = ScriptedCore("ask" to step("setAlarm", alarmSec), "tap" to step("setAlarm", alarmSec + 60))
        val strap = AlarmStrap(DeviceFamily.WHOOP4, alarm = null)
        val c = app(core)
        c.pair(strap, DeviceFamily.WHOOP4)
        c.pump()
        set(c, "writeInFlight", true)
        c.askStrapAlarm()
        ShadowLooper.idleMainLooper()
        c.strapAlarmTapped(StrapWake.OWN)
        ShadowLooper.idleMainLooper()
        set(c, "writeInFlight", false)
        c.assembly.drainWriteQueue()
        c.pump()
        assertEquals(1, strap.commands.count { it == 66 })
        assertEquals(alarmSec + 60, strap.alarm)
        assertFalse("the first one is no command that failed", "notSent" in core.said)
    }

    /** The core has answered, and the looper has not come to it yet, when the user switches the alarm off. */
    @Test fun aStepFromBeforeATapIsNotTaken() {
        NoopPrefs.setSmartAlarmEnabled(ctx, true)
        val core = ScriptedCore("ask" to step("setAlarm", alarmSec))
        val strap = AlarmStrap(DeviceFamily.WHOOP4, alarm = null)
        val c = app(core)
        val waiting = ArrayDeque<Runnable>()
        c.assembly.commands.strapAlarm.inOrder = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { waiting += block }
        }
        c.pair(strap, DeviceFamily.WHOOP4)
        c.askStrapAlarm()
        waiting.removeFirst().run()
        NoopPrefs.setSmartAlarmEnabled(ctx, false)
        c.strapAlarmTapped(StrapWake.OWN)
        c.pump()
        while (waiting.isNotEmpty()) waiting.removeFirst().run()
        c.pump()
        assertEquals(listOf("ask", "tap"), core.said)
        assertEquals("the user has it off", emptyList<Int>(), strap.commands)
    }

    /** The disk is full for a moment. The step is not taken, and nothing waits for what the strap would have said to it. */
    @Test fun aNoteThatDidNotReachTheDiskLeavesNothingWaiting() {
        val core = ScriptedCore("ask" to step("readAlarm"))
        val strap = AlarmStrap(DeviceFamily.WHOOP4)
        val c = app(core)
        c.pair(strap, DeviceFamily.WHOOP4)
        NoopPrefs.of(ctx).edit().putString("strap.other", "1").commit()
        val folder = File(ctx.dataDir, "shared_prefs")
        assertTrue(folder.setWritable(false))
        try {
            c.askStrapAlarm()
            c.pump()
        } finally {
            folder.setWritable(true)
        }
        assertEquals(emptyList<Int>(), strap.commands)
        assertEquals("• Not known", shown(c).value)
        assertNull("not what only the phone's memory has", NoopPrefs.of(ctx).getString(note, null))
        repeat(2) { c.lookAtStrapAlarm(); ShadowLooper.idleMainLooper() }
        assertEquals(listOf("ask", "silent", "look"), core.said)
        assertFalse(core.told[1].has("alarm"))
        assertEquals("""{"note":3}""", NoopPrefs.of(ctx).getString(note, null))
    }

    @Test fun aStrapThatDoesNotSayWhichAlarmItHoldsIsReportedAsSilent() {
        val core = ScriptedCore("ask" to step("readAlarm"))
        val strap = AlarmStrap(DeviceFamily.WHOOP4)
        strap.answers = false
        val c = app(core)
        c.pair(strap, DeviceFamily.WHOOP4)
        c.askStrapAlarm()
        c.pump(seconds = 6)
        assertEquals(listOf("ask", "silent"), core.said)
    }

    @Test fun theCoreHearsWhichAlarmsAreOn() {
        val phone = SmartAlarmStore.from(ctx)
        val core = ScriptedCore()
        val c = app(core)
        c.pair(AlarmStrap(DeviceFamily.WHOOP4), DeviceFamily.WHOOP4)
        fun wakes(): String { c.lookAtStrapAlarm(); ShadowLooper.idleMainLooper(); return core.told.last().getJSONArray("wakes").toString() }

        assertEquals("[]", wakes())
        phone.targetMinutes = 390
        phone.enabled = true
        assertEquals("the phone's alarm alone is no business of the strap", "[]", wakes())
        NoopPrefs.setBuzzWhoop4WithAlarm(ctx, true)
        assertEquals("""[{"minute":390,"days":[],"minuteByDay":{}}]""", wakes())
        phone.enabled = false
        assertEquals("with the phone's alarm off, buzz the strap asks for nothing (strap-104)", "[]", wakes())
        NoopPrefs.setSmartAlarmMinutes(ctx, 420)
        NoopPrefs.setSmartAlarmWeekdays(ctx, setOf(3, 2))
        NoopPrefs.setSmartAlarmDayOverrides(ctx, mapOf(7 to 540))
        NoopPrefs.setSmartAlarmEnabled(ctx, true)
        assertEquals("""[{"minute":420,"days":[2,3],"minuteByDay":{"7":540}}]""", wakes())
    }

    /** One strap has the strap-only alarm, the other one the phone's. A tap on one of the two moves that one, and not the other. */
    @Test fun eachAlarmIsForTheStrapThatItWasSetFor() {
        val second = "11:22:33:44:55:66"
        val phone = SmartAlarmStore.from(ctx)
        val core = ScriptedCore()
        val c = app(core)
        c.pair(AlarmStrap(DeviceFamily.WHOOP4), DeviceFamily.WHOOP4)
        val other = app(core)
        other.pair(AlarmStrap(DeviceFamily.WHOOP4), DeviceFamily.WHOOP4, address = second)
        /** Each alarm that the core hears of, with the strap that it is for. Which one goes to the strap in hand is the core's to say. */
        fun hears(client: WhoopBleClient): Map<Int, String> {
            client.lookAtStrapAlarm()
            ShadowLooper.idleMainLooper()
            val wakes = core.told.last().getJSONArray("wakes")
            return List(wakes.length()) { wakes.getJSONObject(it) }.associate { it.getInt("minute") to it.optString("strapId") }
        }
        val first = STRAP.lowercase()

        NoopPrefs.setSmartAlarmMinutes(ctx, 360)
        NoopPrefs.setSmartAlarmEnabled(ctx, true)
        c.strapAlarmTapped(StrapWake.OWN)
        assertEquals(mapOf(360 to first), hears(c))
        assertEquals("the other strap's core hears whose it is", mapOf(360 to first), hears(other))

        phone.targetMinutes = 420
        phone.enabled = true
        NoopPrefs.setBuzzWhoop4WithAlarm(ctx, true)
        other.strapAlarmTapped(StrapWake.PHONE)
        for (client in listOf(c, other)) assertEquals("only the one that was tapped moves", mapOf(360 to first, 420 to second), hears(client))

        phone.enabled = false
        other.phoneAlarmTapped()
        assertEquals("switching one off moves none", mapOf(360 to first), hears(other))
        phone.enabled = true
        other.phoneAlarmTapped()
        other.strapAlarmTapped(StrapWake.OWN)
        for (client in listOf(c, other)) assertEquals(mapOf(360 to second, 420 to second), hears(client))
    }

    /** Version 0.2 set two alarms and wrote down no strap. The one that links is told of them, and nobody writes it in for the user. */
    @Test fun anAlarmWithoutAStrapGetsOneOnlyFromTheUser() {
        val phone = SmartAlarmStore.from(ctx)
        phone.targetMinutes = 420
        phone.enabled = true
        NoopPrefs.setBuzzWhoop4WithAlarm(ctx, true)
        NoopPrefs.setSmartAlarmMinutes(ctx, 360)
        NoopPrefs.setSmartAlarmEnabled(ctx, true)
        val waits: JSONObject.() -> Unit = { put("state", "forNoStrapYet").put("isOneWithoutStrap", true) }
        val core = ScriptedCore("linked" to waits, "look" to waits, "look" to waits)
        val strap = AlarmStrap(DeviceFamily.WHOOP4, alarm = null)
        val c = app(core)
        c.pair(strap, DeviceFamily.WHOOP4)
        c.connect(DeviceFamily.WHOOP4)
        fun straps(): List<String?> = core.told.last().getJSONArray("wakes").let { all -> List(all.length()) { all.getJSONObject(it).opt("strapId") as String? } }
        assertEquals(listOf(null, null), straps())
        assertEquals(emptyList<Int>(), strap.commands)

        val question = shown(c).question
        assertEquals(StrapAlarmQuestion(STRAP.lowercase(), StrapAlarmQuestion.About.STRAP), question)
        assertEquals("The alarm waits, because Goose does not know which strap it is for", shown(c).text.line)
        c.strapAlarmIsFor("11:22:33:44:55:66")
        ShadowLooper.idleMainLooper()
        assertEquals("the page showed another strap", "look" to listOf(null, null), core.said.last() to straps())
        c.strapAlarmIsFor(question!!.strap)
        ShadowLooper.idleMainLooper()
        assertEquals("tap" to listOf<String?>(STRAP.lowercase(), STRAP.lowercase()), core.said.last() to straps())
    }

    /** The alarm of an app from before the core's rule: 0.2.1 and 0.2.2 kept one, for whichever strap had it last. */
    @Test fun whatAnEarlierVersionSentIsToldOnce() {
        val core = ScriptedCore()
        val c = app(core)
        NoopPrefs.of(ctx).edit().putLong("alarm.lastArmSentEpoch", alarmSec).putLong("alarm.lastArmAt", 1_800_000_000_000L)
            .putString("alarm.lastArmDeviceId", c.assembly.deviceId).commit()
        c.pair(AlarmStrap(DeviceFamily.WHOOP4), DeviceFamily.WHOOP4)
        repeat(2) { c.lookAtStrapAlarm(); ShadowLooper.idleMainLooper() }
        assertEquals("""{"alarmSec":$alarmSec,"atSec":1800000000}""", core.told[0].getJSONObject("before").toString())
        assertFalse(core.told[1].has("before"))
        assertEquals(0L, NoopPrefs.of(ctx).getLong("alarm.lastArmSentEpoch", 0L))
    }

    /** Another strap comes first after the update. The alarm on the first one can still ring, and nobody else knows of it. */
    @Test fun whatAnEarlierVersionSentWaitsForItsOwnStrap() {
        val core = ScriptedCore()
        val c = app(core)
        NoopPrefs.of(ctx).edit().putLong("alarm.lastArmSentEpoch", alarmSec).putLong("alarm.lastArmAt", 1_800_000_000_000L)
            .putString("alarm.lastArmDeviceId", "not-this-one").commit()
        c.pair(AlarmStrap(DeviceFamily.WHOOP4), DeviceFamily.WHOOP4)
        c.lookAtStrapAlarm()
        ShadowLooper.idleMainLooper()
        assertFalse(core.told[0].has("before"))
        assertEquals(alarmSec, NoopPrefs.of(ctx).getLong("alarm.lastArmSentEpoch", 0L))
    }

    /** The question was open while the user took another strap: neither answer is for that one. */
    @Test fun anAnswerCountsOnlyForTheStrapThatWasAskedAbout() {
        val core = ScriptedCore(
            "look" to state("clearQuestion", "stateSec" to alarmSec), "leave" to state("leftOnStrap", "stateSec" to alarmSec, "mayRingSec" to alarmSec),
        )
        val strap = AlarmStrap(DeviceFamily.WHOOP5)
        val c = app(core)
        c.pair(strap, DeviceFamily.WHOOP5)
        fun answered(strapAskedAbout: String?, isYes: Boolean): String {
            c.answerStrapAlarm(strapAskedAbout, isYes)
            ShadowLooper.idleMainLooper()
            return core.said.last()
        }
        c.lookAtStrapAlarm()
        ShadowLooper.idleMainLooper()
        val question = shown(c).question
        assertEquals(StrapAlarmQuestion(STRAP.lowercase(), StrapAlarmQuestion.About.CLEAR), question)
        assertEquals("leave", answered(question!!.strap, isYes = false))
        assertEquals("• Can still buzz", shown(c).value)
        assertEquals("a yes is still taken", question, shown(c).question)
        assertEquals("allow", answered(question.strap, isYes = true))
        for (isYes in listOf(true, false)) assertEquals("look", answered("11:22:33:44:55:66", isYes))
        assertEquals("nothing but a step of the core reaches the strap", emptyList<Int>(), strap.commands)
    }

    /** Paired again, a strap that was taken out of the list is asked about again. The core takes the yes out of its note (strap-107). */
    @Test fun aStrapThatLeavesTheListIsForgottenByTheCore() {
        val core = ScriptedCore()
        val c = app(core)
        NoopPrefs.of(ctx).edit().putString(note, """{"note":7}""").commit()
        fun leavesTheList(address: String) {
            val end = CoroutineScope(Dispatchers.IO).async { c.assembly.letGoOf("whoop-gone", address) }
            while (!end.isCompleted) { ShadowLooper.idleMainLooper(); Thread.sleep(5) }
            assertFalse("it was not on the link", runBlocking { end.await() })
        }
        leavesTheList("11:22:33:44:55:66")
        assertEquals("a strap without a note never had a yes", emptyList<String>(), core.said)
        leavesTheList(STRAP)
        assertEquals(listOf("forgotten"), core.said)
        val told = core.told.single()
        assertEquals(STRAP.lowercase() to 7, told.getString("strapId") to told.getJSONObject("alarm").getInt("note"))
        assertEquals("what the core gave back is on the disk", """{"note":1}""", NoopPrefs.of(ctx).getString(note, null))
        assertNull("no page shows it", c.strapAlarmSaid.value)
    }

    /** Twice a minute a linked strap is looked after. The core is asked only when it said so, or when a setting changed. */
    @Test fun aQuietLinkAsksTheCoreOnlyWhenSomethingIsDue() {
        val now = System.currentTimeMillis() / 1000L
        val core = ScriptedCore("look" to state("set", "stateSec" to alarmSec, "lookAgainSec" to now + 3_600))
        val c = app(core)
        c.pair(AlarmStrap(DeviceFamily.WHOOP4), DeviceFamily.WHOOP4)
        fun tick() { c.assembly.strapAlarmByClock(); ShadowLooper.idleMainLooper() }
        repeat(3) { tick() }
        assertEquals(1, core.told.size)
        NoopPrefs.setSmartAlarmEnabled(ctx, true)
        core.script = listOf("look" to state("maybeStillOnStrap", "stateSec" to alarmSec, "lookAgainSec" to now - 1))
        tick()
        assertEquals("another setting", 2, core.told.size)
        tick()
        assertEquals("the core said when", 3, core.told.size)
    }

    @Test fun a5MGsAnswersAreHandedOnAsTheyCome() {
        val core = ScriptedCore("ask" to step("setAlarm", alarmSec), "sent" to step("readAlarm"), "held" to step("clearAlarm"))
        val strap = AlarmStrap(DeviceFamily.WHOOP5, alarm = null)
        val c = app(core)
        c.pair(strap, DeviceFamily.WHOOP5)
        c.askStrapAlarm()
        c.pump()
        assertEquals("a step of the core needs no other consent here, and the question goes out too", listOf(66, 67), strap.commands)
        fun answer(command: Int, result: Int, vararg body: Byte) =
            c.assembly.handleFrame(SyntheticStrap.sealInner(byteArrayOf(36, 1, command.toByte(), 1, result.toByte()) + body))
        // Unsolicited clear reply before clearAlarm is active must be dropped.
        answer(69, 3)
        answer(66, 2)
        answer(66, 1)
        answer(67, 2)
        answer(67, 1, 9, 8, 7, 6, 5, 4, 3)
        c.pump()
        assertEquals(listOf(66, 67, 69), strap.commands)
        answer(69, 2)
        answer(69, 3)
        // Duplicate reply after awaitingResult was already consumed must be dropped.
        answer(69, 1)
        ShadowLooper.idleMainLooper()
        val heard = core.told.drop(2).filter { it.getString("say") != "sent" }
            .map { listOf(it.getString("say"), it.opt("isAccepted"), it.opt("body")) }
        assertEquals("a 2 says not yet", listOf(listOf("setResult", true, null), listOf("held", true, "09080706050403"), listOf("clearResult", false, null)), heard)
    }

    /** The names of the core's states, doubts and times, each in the form that the formatter words. */
    @Test fun everyAnswerOfTheCoreHasItsForm() {
        fun said(state: String, doubt: String? = null) = StrapAlarmSaid.of(
            JSONObject().put("state", state).put("doubt", doubt).put("stateSec", 7).put("alarmSec", 6).put("mayRingSec", 5).put("sentAtSec", 4)
                .put("lookAgainSec", 3).put("isTriedAgain", true).put("strapClock", 2).put("phoneClock", 1),
            isReachable = true, strap = "s",
        )
        for ((name, form) in mapOf(
            "off" to State.Off, "working" to State.Working, "set" to State.Set(7), "strapAway" to State.StrapAway(7),
            "needsPermission" to State.NeedsPermission, "clockQuestion" to State.ClockQuestion(2, 1), "maybeStillOnStrap" to State.MaybeStillOnStrap(7),
            "clearQuestion" to State.ClearQuestion(7), "leftOnStrap" to State.LeftOnStrap(7), "forAnotherStrap" to State.ForAnotherStrap,
            "forNoStrapYet" to State.ForNoStrapYet,
            "a state of a later version" to State.NotKnown, "notConfirmed" to State.NotKnown,
        )) assertEquals(name, form, said(name).alarm.state)
        for ((name, form) in mapOf(
            "strapHolds" to Doubt.StrapHolds(7), "anotherAlarm" to Doubt.AnotherAlarm(7), "strapHoldsNothing" to Doubt.StrapHoldsNothing,
            "refused" to Doubt.Refused, "acceptedWithoutTime" to Doubt.AcceptedWithoutTime, "answerNotReadable" to Doubt.AnswerNotReadable,
            "noAnswer" to Doubt.NoAnswer, "clockNotRead" to Doubt.ClockNotRead, "clockNotSet" to Doubt.ClockNotSet,
        )) assertEquals(name, State.NotConfirmed(form), said("notConfirmed", name).alarm.state)
        val away = StrapAlarmSaid.of(JSONObject().put("state", "strapAway"), isReachable = false)
        assertEquals("left out is not known", listOf(State.StrapAway(null), null, null), listOf(away.alarm.state, away.alarm.alarmSec, away.lookAgainSec))
        assertEquals(listOf<Any?>(6L, 5L, 4L, true, true, "s", 3L), said("off").let {
            listOf(it.alarm.alarmSec, it.alarm.mayRingSec, it.alarm.sentAtSec, it.alarm.isReachable, it.alarm.isTriedAgain, it.strap, it.lookAgainSec)
        })
    }

    /** What stands around the formatter's words: the question, the button, and the lines about more than the strap. */
    @Test fun aPageAsksAndChecksOnlyWhereThatLeadsToSomething() {
        fun page(state: String, doubt: String? = null) =
            shown(StrapAlarmSaid.of(JSONObject().put("state", state).put("doubt", doubt).put("alarmSec", alarmSec), isReachable = true, strap = "s"))
        val set = StrapAlarmQuestion("s", StrapAlarmQuestion.About.SET)
        assertEquals(listOf(set, set), listOf(page("needsPermission").question, page("notConfirmed", "anotherAlarm").question))
        assertEquals("Set alarm" to "Keep off", set.yes to set.no)
        assertFalse("the question comes first", page("needsPermission").canBeChecked)
        assertTrue(page("notConfirmed", "noAnswer").canBeChecked)
        assertFalse("this strap has none", page("forAnotherStrap").canBeChecked)
        assertEquals("Strap · • Set for another strap", page("forAnotherStrap").row)
        val noStrap = shown(StrapAlarmSaid.of(JSONObject().put("state", "forNoStrapYet").put("isOneWithoutStrap", true), isReachable = false))
        assertEquals("with no strap in hand there is none to say yes to, and none to ask", null to false, noStrap.question to noStrap.canBeChecked)
        assertNull(page("off").row)
        assertEquals("Phone 06:30 · Strap · Being set", alarmsLine("Phone 06:30", page("working")))
        assertEquals("Alarms off", alarmsLine(null, page("off")))
        assertEquals("Off while the phone's alarm is off", strapBuzzLine(on = true, phoneOn = false, strap = page("working")))
    }
}

/** The same through the app's own view model. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class AppStrapAlarmTest {
    @get:Rule val viewModels = ViewModelStoreRule()

    /** strap-104: a card of the Concierge changes the phone's alarm in its store. The planner showed the old one until the app started again. */
    @Test fun aCardOfTheConciergeChangesThePlannerAndTheStrap() {
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
        val core = ScriptedCore()
        vm.ble.assembly.commands.strapAlarm.askCore = core
        vm.ble.assembly.commands.strapAlarm.inOrder = Dispatchers.Unconfined
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        vm.setBuzzWhoop4Enabled(true)
        assertTrue(vm.setPhoneAlarmEnabled(true))
        ShadowLooper.idleMainLooper()
        core.told.clear()

        fun card(command: ConciergeCommand.SetPhoneAlarm) {
            runBlocking { AndroidConciergeCommitSink(app, app.repository).applyPhoneAlarm(command) }
            repeat(20) { Thread.sleep(5); ShadowLooper.idleMainLooper() }
        }
        card(ConciergeCommand.SetPhoneAlarm(enabled = true, targetMinutes = 395, weekdays = setOf(2)))
        assertEquals(395 to setOf(2), vm.phoneAlarmTargetMinutes.value to vm.phoneAlarmWeekdays.value)
        assertEquals(395, core.told.last().getJSONArray("wakes").getJSONObject(0).getInt("minute"))
        card(ConciergeCommand.SetPhoneAlarm(enabled = false))
        assertFalse(vm.phoneAlarmEnabled.value)
        assertEquals("tap" to 0, core.told.last().let { it.getString("say") to it.getJSONArray("wakes").length() })

        // "Keep off" turns the switches back. Nothing was sent, so there is nothing for the core to leave or to allow.
        vm.setSmartAlarmEnabled(true)
        core.told.clear()
        vm.answerStrapAlarm(StrapAlarmQuestion("a strap", StrapAlarmQuestion.About.SET), isYes = false)
        repeat(20) { Thread.sleep(5); ShadowLooper.idleMainLooper() }
        assertEquals(listOf(false, false), listOf(vm.smartAlarmEnabled.value, vm.buzzWhoop4Enabled.value))
        assertEquals(emptyList<String>(), core.said.filter { it == "allow" || it == "leave" })
        assertEquals("tap" to 0, core.told.last().let { it.getString("say") to it.getJSONArray("wakes").length() })
    }
}
