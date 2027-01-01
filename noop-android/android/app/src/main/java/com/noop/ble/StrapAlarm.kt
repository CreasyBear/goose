package com.noop.ble

import android.content.Context
import android.os.Looper
import com.noop.alarm.SmartAlarmStore
import com.noop.biohack.format.GooseStrapAlarm
import com.noop.biohack.format.GooseStrapAlarm.Doubt
import com.noop.biohack.format.GooseStrapAlarm.State
import com.noop.core.CoreBle
import com.noop.prefs.NoopPrefs
import com.noop.protocol.AlarmPayload
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.domain.GooseSessionClocks
import com.noop.sample.inSample
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** How long a strap gets to say which alarm it holds. */
private const val ALARM_ANSWER_WAIT_MS = 5_000L

/** What the core keeps of the alarm of each strap, by the strap's address. */
private const val ALARM_NOTE = "strap.alarm."

/** What a version before the core's rule kept: one alarm, for whichever strap had it last. */
private const val OLD_EPOCH = "alarm.lastArmSentEpoch"
private const val OLD_DEVICE = "alarm.lastArmDeviceId"
private const val OLD_SENT_AT = "alarm.lastArmAt"

/** Stands for the strap while the user has none. */
private const val NO_STRAP_YET = "none"

/**
 * An alarm of Goose's that can ring the strap. [key] has the strap that it was set for: the one in hand at that tap, or the one that the user
 * named since ([strapAlarmIsFor]). It is empty when there was none, and for an alarm of a version that did not write it down. Nobody
 * fills it in for the user: the core sends such an alarm to no strap, and the page asks.
 */
internal enum class StrapWake(val key: String) {
    /** The "Strap-only alarm". */
    OWN("strap.alarmFor"),

    /** The phone's, while "Buzz the strap at earliest wake" is on with it. */
    PHONE("strap.phoneAlarmFor"),
}

/** What happened, in the words of the core's `strapAlarm` call (`CoreStrapAlarm.swift` says what each one means). */
internal enum class StrapAlarmEvent(val word: String) {
    TAP("tap"), ALLOW("allow"), LEAVE("leave"), FORGOTTEN("forgotten"), ASK("ask"), LINKED("linked"), LOOK("look"), SENT("sent"),
    NOT_SENT("notSent"), CLOCK("clock"), HELD("held"), SET_RESULT("setResult"), CLEAR_RESULT("clearResult"), STRAP_SET("strapSet"),
    STRAP_CLEARED("strapCleared"), SILENT("silent");

    /** What the core said before it is not what the user wants any more. */
    val isOfTheUser: Boolean get() = this == TAP || this == ALLOW || this == LEAVE
}

/** An alarm command on its way through the queue. [epochSec] is the alarm's time, and null for a clear. Each command is an object of its own. */
internal class StrapAlarmWrite(val epochSec: Long?, val stillCurrent: () -> Boolean = { true }) {
    var awaitingResult = false
}

/** The core's last word about the alarm of [strap], the one in hand. The formatter words [alarm] for every page. */
internal data class StrapAlarmSaid(val alarm: GooseStrapAlarm, val strap: String? = null, val lookAgainSec: Long? = null) {
    companion object {
        /** The core gave no answer. Nothing is sent then. */
        val UNKNOWN = StrapAlarmSaid(
            GooseStrapAlarm(State.NotKnown, alarmSec = null, mayRingSec = null, sentAtSec = null, isReachable = false, isTriedAgain = false),
        )

        fun of(answer: JSONObject, isReachable: Boolean, strap: String? = null): StrapAlarmSaid {
            fun sec(name: String) = if (answer.isNull(name)) null else answer.getLong(name)
            fun stated() = answer.getLong("stateSec")
            val doubt = when (answer.optString("doubt")) {
                "strapHolds" -> Doubt.StrapHolds(stated())
                "anotherAlarm" -> Doubt.AnotherAlarm(sec("stateSec"))
                "strapHoldsNothing" -> Doubt.StrapHoldsNothing
                "refused" -> Doubt.Refused
                "acceptedWithoutTime" -> Doubt.AcceptedWithoutTime
                "answerNotReadable" -> Doubt.AnswerNotReadable
                "noAnswer" -> Doubt.NoAnswer
                "clockNotRead" -> Doubt.ClockNotRead
                "clockNotSet" -> Doubt.ClockNotSet
                else -> null
            }
            val state = when (answer.getString("state")) {
                "off" -> State.Off
                "working" -> State.Working
                "set" -> State.Set(stated())
                "strapAway" -> State.StrapAway(sec("stateSec"))
                "needsPermission" -> State.NeedsPermission
                "clockQuestion" -> State.ClockQuestion(answer.getLong("strapClock"), answer.getLong("phoneClock"))
                "maybeStillOnStrap" -> State.MaybeStillOnStrap(stated())
                "clearQuestion" -> State.ClearQuestion(stated())
                "leftOnStrap" -> State.LeftOnStrap(stated())
                "forAnotherStrap" -> State.ForAnotherStrap
                "forNoStrapYet" -> State.ForNoStrapYet
                "notConfirmed" -> doubt?.let(State::NotConfirmed) ?: State.NotKnown
                else -> State.NotKnown
            }
            return StrapAlarmSaid(
                GooseStrapAlarm(
                    state, alarmSec = sec("alarmSec"), mayRingSec = sec("mayRingSec"), sentAtSec = sec("sentAtSec"),
                    isReachable = isReachable, isTriedAgain = answer.optBoolean("isTriedAgain"),
                    isOneWithoutStrap = answer.optBoolean("isOneWithoutStrap"),
                ),
                strap = strap, lookAgainSec = sec("lookAgainSec"),
            )
        }
    }
}

/**
 * The alarm on the strap. The rule is the core's (`StrapAlarm`), for both phones: what is sent and when, what may be cleared, what
 * counts as set, and when the user is asked first. This file tells the core what happened, writes down what it gives back, and
 * carries out the one step it names. [sendCommand] refuses 66 and 69 from anyone else.
 */
internal class StrapAlarmState {
    /** Asks the core. A test puts its own answers here. */
    internal var askCore: (JSONObject) -> JSONObject? = CoreBle::strapAlarm

    /** One event after the other: each goes by what the core made of the one before. */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal var inOrder: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    internal val said = MutableStateFlow<StrapAlarmSaid?>(null)

    /** Set only while this file hands a command to the queue. */
    @Volatile internal var handingOver: StrapAlarmWrite? = null
        private set

    /** The command that the core asked for last. One that still waits in the queue from before it does not go out any more. */
    @Volatile internal var current: StrapAlarmWrite? = null

    /** The core's last note did not reach the disk, so its step was not taken. */
    @Volatile internal var isNoteUnsaved = false

    /** How often the user changed or answered something. A step from before the last time is not taken any more. Only on the looper. */
    @Volatile internal var timesTapped = 0

    /** The question to the strap that is still open. */
    internal var awaited: (() -> Boolean)? = null

    /** The settings and the zone that the core heard last from [strapAlarmByClock]. */
    internal var lookedAt: String? = null

    internal fun <T> handOver(write: StrapAlarmWrite, send: () -> T): T {
        handingOver = write
        try { return send() } finally { handingOver = null }
    }
}

// MARK: - What the user does

/** A tap changed [wake], and the settings already say so. If it is on, it is for the strap in hand now. The other alarm stays where it was. */
internal fun WhoopClientAssembly.strapAlarmTapped(wake: StrapWake) {
    if (inSample()) return
    if (Looper.myLooper() != handler.looper) {
        handler.post { strapAlarmTapped(wake) }
        return
    }
    if (wake in strapWakes(context)) keepStrapOf(listOf(wake), alarmStrap().orEmpty())
    tellStrapAlarm(StrapAlarmEvent.TAP)
}

/** The user says that the alarms that wait for their strap are for [strap], which the page showed. It counts for no other that is in hand by now. */
internal fun WhoopClientAssembly.strapAlarmIsFor(strap: String?) {
    if (inSample()) return
    if (Looper.myLooper() != handler.looper) {
        handler.post { strapAlarmIsFor(strap) }
        return
    }
    if (strap == null || strap != alarmStrap()) return lookAtStrapAlarm()
    keepStrapOf(strapWakes(context).keys.filter { strapOf(it) == null }, strap)
    tellStrapAlarm(StrapAlarmEvent.TAP)
}

/** The strap that [wake] was set for. Null while the user has not said which. */
private fun WhoopClientAssembly.strapOf(wake: StrapWake): String? = NoopPrefs.of(context).getString(wake.key, null)?.ifEmpty { null }

private fun WhoopClientAssembly.keepStrapOf(wakes: List<StrapWake>, strap: String) {
    val isKept = NoopPrefs.of(context).edit().apply { wakes.forEach { putString(it.key, strap) } }.commit()
    if (!isKept) log("Alarm: the phone could not write down which strap it is for")
}

/** A tap changed the phone's alarm. With "Buzz the strap" off that is no business of the strap. */
internal fun WhoopClientAssembly.phoneAlarmTapped() {
    if (NoopPrefs.buzzWhoop4WithAlarm(context)) strapAlarmTapped(StrapWake.PHONE)
}

/**
 * The user's word about [strap], which cannot say whose alarm it holds, and the core keeps it for that one. [isYes]: Goose sets and clears
 * its alarms there. No: what is there stays there. It counts for no other strap that is in hand by now.
 */
internal fun WhoopClientAssembly.answerStrapAlarm(strap: String?, isYes: Boolean) {
    if (inSample()) return
    if (Looper.myLooper() != handler.looper) {
        handler.post { answerStrapAlarm(strap, isYes) }
        return
    }
    if (strap == alarmStrap()) tellStrapAlarm(if (isYes) StrapAlarmEvent.ALLOW else StrapAlarmEvent.LEAVE) else lookAtStrapAlarm()
}

/**
 * The user took the strap at [address] out of the list, so the yes for it goes. Its step is always to wait. The note has it when this
 * returns, or the log says why not. Without a note there was never a yes.
 */
internal suspend fun WhoopClientAssembly.strapAlarmForgotten(address: String): AlarmCleanup = withContext(commands.strapAlarm.inOrder) {
    if (inSample()) return@withContext AlarmCleanup.Pending
    val strap = address.trim().lowercase()
    if (!NoopPrefs.of(context).contains(ALARM_NOTE + strap)) return@withContext AlarmCleanup.Done
    val told = JSONObject().put("say", StrapAlarmEvent.FORGOTTEN.word).put("strapId", strap).put("isReachable", false)
        .put("now", GooseSessionClocks.current().nowSec())
    val answer = com.noop.core.runCatchingCancellable { askCoreOfStrapAlarm(told, strap) }.getOrNull()
    if (answer == null) {
        log("Alarm cleanup pending for a removed strap")
        AlarmCleanup.Pending
    } else AlarmCleanup.Done
}

internal enum class AlarmCleanup { Done, Pending }

/** The user asks which alarm the strap holds. */
internal fun WhoopClientAssembly.askStrapAlarm() = tellStrapAlarm(StrapAlarmEvent.ASK)

/** Something that the alarm goes by may have changed, or a page wants to know how it stands. */
internal fun WhoopClientAssembly.lookAtStrapAlarm() = tellStrapAlarm(StrapAlarmEvent.LOOK)

// MARK: - What the strap and the link do

/** This strap is paired and through with the connect's own commands. */
internal fun WhoopClientAssembly.strapAlarmLinked() = tellStrapAlarm(StrapAlarmEvent.LINKED)

/**
 * Called twice a minute while a strap is linked ([keepAliveFire]). The core is asked when it said so, or when a setting or the time
 * zone is another one than at the last look.
 */
internal fun WhoopClientAssembly.strapAlarmByClock() {
    if (inSample()) return
    if (!isStrapAlarmReachable()) return
    val alarm = commands.strapAlarm
    val now = "${strapWakes(context).values} ${GooseSessionClocks.current().zone.id}"
    val said = alarm.said.value
    val isDue = said == null || said.alarm.state == State.NotKnown || said.lookAgainSec?.let { GooseSessionClocks.current().nowSec() >= it } == true
    if (!isDue && now == alarm.lookedAt) return
    alarm.lookedAt = now
    lookAtStrapAlarm()
}

/** [write] has left the phone. */
internal fun WhoopClientAssembly.strapAlarmLeft(write: StrapAlarmWrite) {
    if (!isStrapAlarmAsked(write)) return
    write.awaitingResult = true
    tellStrapAlarm(StrapAlarmEvent.SENT)
}

/** The queue gave [write] up, or a gate refused it. */
internal fun WhoopClientAssembly.strapAlarmNotOut(write: StrapAlarmWrite) {
    if (write !== commands.strapAlarm.current) return
    commands.strapAlarm.current = null
    if (link.gatt != null) tellStrapAlarm(StrapAlarmEvent.NOT_SENT)
}

/** Whether the core still wants [write]. That can change while the command waits in the queue. */
internal fun WhoopClientAssembly.isStrapAlarmAsked(write: StrapAlarmWrite): Boolean =
    !inSample() && write === commands.strapAlarm.current && write.stillCurrent()

/** The strap answered which alarm it holds. [body] is what follows the result code, and only a 5/MG says whether it [isAccepted]. */
internal fun WhoopClientAssembly.strapAlarmHeld(body: ByteArray, isAccepted: Boolean) {
    if (inSample() || commands.strapAlarm.awaited?.invoke() != true) return
    commands.strapAlarm.awaited = null
    tellStrapAlarm(StrapAlarmEvent.HELD, "body" to body.joinToString("") { "%02x".format(it) }, "isAccepted" to isAccepted)
}

/** A 5/MG took or refused the command that sets ([clear] false) or clears its alarm. */
internal fun WhoopClientAssembly.strapAlarmAnswered(clear: Boolean, isAccepted: Boolean) {
    val write = commands.strapAlarm.current ?: return
    if (clear != (write.epochSec == null) || !write.awaitingResult || !isStrapAlarmAsked(write)) return
    write.awaitingResult = false
    tellStrapAlarm(if (clear) StrapAlarmEvent.CLEAR_RESULT else StrapAlarmEvent.SET_RESULT, "isAccepted" to isAccepted)
}

/** The strap says by itself that its alarm was set or cleared, live and not out of its history. */
internal fun WhoopClientAssembly.strapAlarmChanged(clear: Boolean) =
    tellStrapAlarm(if (clear) StrapAlarmEvent.STRAP_CLEARED else StrapAlarmEvent.STRAP_SET)

// MARK: - The core's turn

private fun WhoopClientAssembly.isStrapAlarmReachable() = link.gatt != null && projection._state.value.bonded

/**
 * Tells the core of [event], with what the phone knows at this moment. What the core gives back for this strap is on the disk before its
 * step is carried out, so a phone that dies between the two finds at the next link that the strap was to be told, and asks it.
 */
private fun WhoopClientAssembly.tellStrapAlarm(event: StrapAlarmEvent, vararg more: Pair<String, Any>) {
    if (inSample()) return
    if (Looper.myLooper() != handler.looper) {
        handler.post { tellStrapAlarm(event, *more) }
        return
    }
    val alarm = commands.strapAlarm
    if (event.isOfTheUser || event == StrapAlarmEvent.LINKED) {
        alarm.awaited = null
        alarm.timesTapped++
        alarm.current = null   // a command that still waits in the queue does not go out
    }
    val tapsBefore = alarm.timesTapped
    val gatt = link.gatt
    val generation = history.connectGeneration
    val strap = alarmStrap()
    val isReachable = isStrapAlarmReachable()
    val family = link.connectedFamily.takeIf { gatt != null }
        ?: DeviceFamily.WHOOP5.takeIf { projection._state.value.whoop5Detected }
    val told = JSONObject().put("say", event.word).put("strapId", strap ?: NO_STRAP_YET).put("isReachable", isReachable)
        .put("now", GooseSessionClocks.current().nowSec())
    family?.let { told.put("kind", it.name.lowercase()) }
    for ((name, value) in more) told.put(name, value)
    fun current() = !inSample() && alarm.timesTapped == tapsBefore && history.connectGeneration == generation &&
        link.gatt === gatt && strap == alarmStrap()
    ioScope.launch(alarm.inOrder) {
        if (!current()) return@launch
        val answer = com.noop.core.runCatchingCancellable { askCoreOfStrapAlarm(told, strap, ::current) }
            .onFailure { log("Alarm: the core could not be asked: ${it.javaClass.simpleName}") }.getOrNull()
        handler.post {
            // The user changed something while the core was asked. Its answer to that comes next, and this one is older.
            if (!current()) return@post
            alarm.said.value = answer?.second ?: StrapAlarmSaid.UNKNOWN
            if (answer != null && isReachable && gatt != null && isCurrentLink(gatt, generation) && isStrapAlarmReachable()) carryOutAlarmStep(answer.first, ::current)
        }
    }
}

private fun WhoopClientAssembly.askCoreOfStrapAlarm(told: JSONObject, strap: String?, current: () -> Boolean = { !inSample() }): Pair<JSONObject, StrapAlarmSaid>? {
    val alarm = commands.strapAlarm
    val prefs = NoopPrefs.of(context)
    // The step before this was never taken. The core may wait for what the strap says to it, and nobody asked the strap.
    if (alarm.isNoteUnsaved && told.getString("say") == StrapAlarmEvent.LOOK.word) told.put("say", StrapAlarmEvent.SILENT.word)
    // All that are on, each with its strap. Which of them this strap gets is the core's to say.
    told.put("wakes", JSONArray(strapWakes(context).map { (which, wake) -> wake.put("strapId", strapOf(which)) }))
    told.put("zone", GooseSessionClocks.current().zone.id)
    lastStrapClockSet(context, strap)?.let { told.put("clockSetSec", it.atSec) }
    val kept = prefs.getString(ALARM_NOTE + strap, null)
    val note = kept?.let { com.noop.core.runCatchingCancellable { JSONObject(it) }.getOrNull() ?: return null }
    val before = if (note == null) alarmBeforeTheCore() else null
    told.put("alarm", note).put("before", before)

    val answer = alarm.askCore(told) ?: return null
    if (!current()) return null
    val next = answer.getJSONObject("alarm").toString()
    if (strap != null && next != kept) {
        if (!prefs.edit().putString(ALARM_NOTE + strap, next).commit()) {
            alarm.isNoteUnsaved = true
            // The phone's memory took it all the same. What counts is what the disk has.
            prefs.edit().putString(ALARM_NOTE + strap, kept).commit()
            log("Alarm: the phone could not write down what the strap is told, so it is told nothing")
            return null
        }
        // Only now, and only by the strap that it is about: another one can come first.
        if (before != null) prefs.edit().remove(OLD_EPOCH).remove(OLD_DEVICE).remove(OLD_SENT_AT).apply()
    }
    alarm.isNoteUnsaved = false
    return answer to StrapAlarmSaid.of(answer, isReachable = told.getBoolean("isReachable"), strap = strap)
}

private fun WhoopClientAssembly.alarmBeforeTheCore(): JSONObject? {
    val prefs = NoopPrefs.of(context)
    val epoch = prefs.getLong(OLD_EPOCH, 0L)
    if (epoch <= 0L || prefs.getString(OLD_DEVICE, null) != deviceId) return null
    return JSONObject().put("alarmSec", epoch).put("atSec", prefs.getLong(OLD_SENT_AT, 0L) / 1000L)
}

private fun WhoopClientAssembly.carryOutAlarmStep(answer: JSONObject, current: () -> Boolean) {
    val alarm = commands.strapAlarm
    when (val step = answer.getString("step")) {
        "wait" -> Unit
        "readClock" -> withStrapClock { behindSec ->
            if (!current()) return@withStrapClock
            if (behindSec == null) tellStrapAlarm(StrapAlarmEvent.SILENT)
            else tellStrapAlarm(StrapAlarmEvent.CLOCK, "strapClock" to GooseSessionClocks.current().nowSec() - behindSec)
        }
        // StrapClock.kt heard the same answer of the strap, and it alone sets the clock. The core asks for the time again.
        "setClock" -> tellStrapAlarm(StrapAlarmEvent.SENT)
        "readAlarm" -> {
            val question: () -> Boolean = { current() && isStrapAlarmReachable() }
            alarm.awaited = question
            if (!send(CommandNumber.GET_ALARM_TIME, byteArrayOf(0x01))) {
                alarm.awaited = null
                tellStrapAlarm(StrapAlarmEvent.SILENT)
                return
            }
            runOnThisLink(ALARM_ANSWER_WAIT_MS) {
                if (alarm.awaited === question && current()) {
                    alarm.awaited = null
                    tellStrapAlarm(StrapAlarmEvent.SILENT)
                }
            }
        }
        "setAlarm" -> writeStrapAlarm(StrapAlarmWrite(answer.getLong("stepSec"), current))
        "clearAlarm" -> writeStrapAlarm(StrapAlarmWrite(null, current))
        else -> log("Alarm: this version does not know the step $step")
    }
}

/** The strap's clock is right by now, so the alarm's time is the strap's time too. */
private fun WhoopClientAssembly.writeStrapAlarm(write: StrapAlarmWrite) {
    val alarm = commands.strapAlarm
    alarm.current = write
    val isWhoop5 = link.connectedFamily == DeviceFamily.WHOOP5
    val epochSec = write.epochSec
    val isQueued = alarm.handOver(write) {
        if (epochSec != null) send(CommandNumber.SET_ALARM_TIME, if (isWhoop5) AlarmPayload.build(epochSec * 1000L) else whoop4AlarmPayload(epochSec))
        else send(CommandNumber.DISABLE_ALARM, if (isWhoop5) AlarmPayload.disableRev2() else byteArrayOf(0x01))
    }
    log("Alarm: " + (if (epochSec != null) "set" else "clear") + if (isQueued) ", queued" else ", not queued")
    if (!isQueued) strapAlarmNotOut(write)
}

// MARK: - What the phone knows

/** The strap on the link, or the one the user has chosen while none is, by its address. Null while nobody knows one. */
internal fun WhoopClientAssembly.strapInHand(): String? {
    val linked = link.lastDeviceAddress.takeIf { link.gatt != null }
    val address = linked ?: target.preferredAddress ?: link.lastDeviceAddress ?: NoopPrefs.lastDevice(context)?.first
    return address?.takeIf { it.isNotBlank() }
}

private fun WhoopClientAssembly.alarmStrap(): String? = strapInHand()?.trim()?.lowercase()

/**
 * The alarms that are on and ring a strap, by the settings as they are stored. A strap has one place, and the core gives it to the earliest
 * of those that are for it.
 */
internal fun strapWakes(context: Context): Map<StrapWake, JSONObject> {
    fun wake(minute: Int, days: Set<Int>, minuteByDay: Map<Int, Int>) = JSONObject().put("minute", minute)
        .put("days", JSONArray(days.sorted()))
        .put("minuteByDay", JSONObject().apply { for ((day, own) in minuteByDay.toSortedMap()) put(day.toString(), own) })
    val phone = SmartAlarmStore.from(context)
    return buildMap {
        if (NoopPrefs.smartAlarmEnabled(context)) {
            put(StrapWake.OWN, wake(NoopPrefs.smartAlarmMinutes(context), NoopPrefs.smartAlarmWeekdays(context), NoopPrefs.smartAlarmDayOverrides(context)))
        }
        if (phone.enabled && NoopPrefs.buzzWhoop4WithAlarm(context)) {
            put(StrapWake.PHONE, wake(phone.targetMinutes, phone.weekdays, phone.targetOverrides))
        }
    }
}

/** What the core keeps of each strap's alarm, for the debug export. */
internal fun strapAlarmNotes(context: Context): List<String> =
    NoopPrefs.of(context).all.filterKeys { it.startsWith(ALARM_NOTE) }.values.map { it.toString() }
