package com.noop.ble

import android.content.Context
import com.noop.core.CoreBle
import com.noop.core.CoreBle.ClockAnswer
import com.noop.core.LiveWaiting
import com.noop.prefs.NoopPrefs
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.SetClockPayload
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** How long a strap gets to say its time before it counts as silent for this request. */
private const val CLOCK_ANSWER_WAIT_MS = 10_000L

/** From setting the clock to reading it back. A second answer to the first request has arrived by then. */
private const val CLOCK_READBACK_DELAY_MS = 3_000L

/** The user's answer waits for the syncs of this link, and looks this often whether one runs. The first one starts within
 *  this time of the handshake, and so does the next part of a long one. */
private const val CLOCK_SYNC_RECHECK_MS = 5_000L

/** An alarm waits no longer than this for the strap to say its time. */
private const val ALARM_WAITS_FOR_CLOCK_MS = 60_000L

/** Within this a difference is the same one the user answered for: both clocks drift by seconds, not minutes. */
private const val SAME_DIFFERENCE_SEC = 600L

/**
 * When Goose last set a strap's clock, and what it changed. [differenceSec] is above zero for a strap that was behind.
 * [isConfirmed] once the strap has said the new time itself. Until then the command was only on its way.
 */
data class StrapClockSet(val atSec: Long, val differenceSec: Long, val byUser: Boolean, val isConfirmed: Boolean = false) {
    /** "it was 42 s behind the phone" */
    val wasOff: String
        get() {
            val sec = kotlin.math.abs(differenceSec)
            val size = when {
                sec < 120 -> "$sec s"
                sec < 3_600 -> "${sec / 60} min"
                sec < 172_800 -> "${sec / 3_600} h ${sec % 3_600 / 60} min"
                else -> "${sec / 86_400} days"
            }
            return "it was $size ${if (differenceSec >= 0) "behind" else "ahead of"} the phone"
        }

    fun stored() = "$atSec|$differenceSec|$byUser|$isConfirmed"

    companion object {
        fun parse(stored: String?): StrapClockSet? {
            val parts = stored?.split("|")?.takeIf { it.size >= 3 } ?: return null
            return StrapClockSet(parts[0].toLongOrNull() ?: return null, parts[1].toLongOrNull() ?: return null, parts[2].toBoolean(),
                isConfirmed = parts.getOrNull(3).toBoolean())
        }
    }
}

/** The user's answer for one strap, kept until the difference is another one. */
internal data class ClockChoice(val set: Boolean, val differenceSec: Long) {
    fun coversDifference(now: Long) = kotlin.math.abs(now - differenceSec) <= SAME_DIFFERENCE_SEC
    fun stored() = "$set|$differenceSec"

    companion object {
        fun parse(stored: String?): ClockChoice? {
            val parts = stored?.split("|")?.takeIf { it.size == 2 } ?: return null
            return ClockChoice(parts[0].toBoolean(), parts[1].toLongOrNull() ?: return null)
        }
    }
}

/** What a strap said about its clock before the device list had named it. [kept] is the same on the disk, for the next start of the app. */
internal class UnnamedClock(val waiting: String, val strapSec: Long, val phoneSec: Long, val kept: LiveWaiting.Segment?)

/** Such a reading's name among the live readings on the disk ([LiveWaiting]). */
internal const val CLOCK_READING = "clock"

/**
 * The strap's clock on this link. It has one owner, this file: read the strap's time, ask the core (`ClockPolicy`), and
 * leave the clock, set it, or put the question to the user. [sendCommand] refuses SET_CLOCK from anyone else.
 *
 * Everything here runs on the BLE looper. A new link starts with nothing known ([linkEnded]).
 */
internal class StrapClockState {
    /** Asks the core. A test puts its own answer here. */
    internal var askCore: (strapSec: Long?, phoneSec: Long, deviceId: String?, timesAsked: Int) -> ClockAnswer? = CoreBle::clockAnswer

    /** How far the strap's clock is behind the phone's; null until this link has settled it. Zero as well when the strap
     *  stays silent: then nobody knows of a difference, and [isKnown] is false. */
    @Volatile internal var behindSec: Long? = null
        private set
    @Volatile private var isKnown = false

    /**
     * The same by the strap's own answer, or null when it gave none. Null as well when the two clocks agree. Both parts are written on
     * the looper and also read off it, by a frame that comes in and by a raw recording. [settle] writes [isKnown] first, so that a reader in
     * between never takes a number for the strap's word that is not.
     */
    internal val answeredBehindSec: Long? get() = behindSec.takeIf { isKnown && it != 0L }

    /** Strap clock lag behind phone wall clock whenever the strap answered on this link, including 0 s. */
    internal val knownBehindSec: Long? get() = behindSec.takeIf { isKnown }

    /** Who asked for the strap's own word ([withStrapClock]). Each hears by how much it is behind, and null when it did not say. */
    internal val waiting = mutableListOf<(Long?) -> Unit>()

    internal var timesAsked = 0

    /** The request that is still open. What belongs to an earlier one finds another here, or none. */
    internal var awaited: Any? = null

    /** The command that sets the clock is on its way, and the request that shows whether the strap took it is still to come. */
    internal var isReadDue = false

    /** The clock is set once on a link. If the strap does not take it, sending it again does not help. */
    internal var setThisLink = false

    /** What was kept about an earlier set, for when the strap does not take this one. */
    internal var setBefore: StrapClockSet? = null

    /** True only while this file writes SET_CLOCK. */
    @Volatile internal var writing = false
        private set

    internal val question = MutableStateFlow<WhoopBleClient.ClockQuestion?>(null)

    /** Not of one link: a strap gets its name also after its link has ended ([nameWaitingClock]). */
    internal val unnamed = mutableListOf<UnnamedClock>()

    internal fun settle(behind: Long, isKnown: Boolean) {
        this.isKnown = isKnown
        behindSec = behind
    }

    internal fun <T> write(send: () -> T): T {
        writing = true
        try { return send() } finally { writing = false }
    }

    internal fun linkEnded() {
        behindSec = null
        isKnown = false
        waiting.clear()
        timesAsked = 0
        awaited = null
        isReadDue = false
        setThisLink = false
        setBefore = null
        question.value = null
    }
}

/** Asks the strap for its time. What follows from the answer, or from none, is [actOnStrapClock]. */
internal fun WhoopClientAssembly.readStrapClock() {
    val clock = commands.strapClock
    val asked = Any()
    clock.timesAsked++
    clock.awaited = asked
    clock.isReadDue = false
    // Without a bond a confirmed write could start pairing, so it is confirmed only on a bonded 5/MG.
    val confirmed = link.connectedFamily == DeviceFamily.WHOOP5 && link.didBond
    send(CommandNumber.GET_CLOCK, byteArrayOf(), withResponse = confirmed)
    // Some 4.0 firmware answers only this form. One answer is enough.
    if (link.connectedFamily == DeviceFamily.WHOOP4) send(CommandNumber.GET_CLOCK, byteArrayOf(0))
    runOnThisLink(CLOCK_ANSWER_WAIT_MS) {
        if (clock.awaited === asked) {
            clock.awaited = null
            judgeStrapClock(strapSec = null, phoneSec = System.currentTimeMillis() / 1000L)
        }
    }
}

/** The strap said its time in a verified answer on this link. */
internal fun WhoopClientAssembly.onStrapClockRead(strapSec: Long, phoneSec: Long) {
    val clock = commands.strapClock
    if (clock.awaited == null) return
    clock.awaited = null
    judgeStrapClock(strapSec, phoneSec)
}

private fun WhoopClientAssembly.judgeStrapClock(strapSec: Long?, phoneSec: Long) {
    val gatt = link.gatt ?: return
    val generation = history.connectGeneration
    val clock = commands.strapClock
    val waiting = projection.waitingStrap
    if (waiting != null && strapSec != null) keepUnnamedClock(waiting, strapSec, phoneSec)
    // The id that the strap's history is stored under.
    val strapId = if (waiting == null) linkedStrapId() else null
    val timesAsked = clock.timesAsked
    ioScope.launch {
        val answer = clock.askCore(strapSec, phoneSec, strapId, timesAsked)
        handler.post { if (isCurrentLink(gatt, generation)) actOnStrapClock(answer) }
    }
}

/**
 * The core keeps what a clock said for its strap, and dates that strap's history by it. It cannot while nobody knows which strap this is,
 * and Goose may set the clock right after: a strap that ran empty never says its old time again. So the reading waits for the name.
 */
private fun WhoopClientAssembly.keepUnnamedClock(waiting: String, strapSec: Long, phoneSec: Long) {
    synchronized(livePersistence.collectorLock) {
        val kept = livePersistence.waiting.add(
            CLOCK_READING, JSONObject().put("deviceId", waiting).put("strapSec", strapSec).put("phoneSec", phoneSec),
        )
        commands.strapClock.unnamed += UnnamedClock(waiting, strapSec, phoneSec, kept)
    }
}

/** The device list has said that the strap which waited under [waiting] is [owner]. */
internal fun WhoopClientAssembly.nameWaitingClock(waiting: String, owner: String) {
    val named = synchronized(livePersistence.collectorLock) { commands.strapClock.unnamed.filter { it.waiting == waiting } }
    if (named.isEmpty()) return
    ioScope.launch {
        livePersistence.storing.withLock {
            for (said in named) {
                if (!synchronized(livePersistence.collectorLock) { commands.strapClock.unnamed.remove(said) }) continue
                if (tellCoreOfClock(said.strapSec, said.phoneSec, owner)) said.kept?.stored()
            }
        }
    }
}

/** Tells the core whose clock said [strapSec]. What to do about it was asked when the strap said it. False when the core did not hear it. */
internal fun WhoopClientAssembly.tellCoreOfClock(strapSec: Long, phoneSec: Long, owner: String): Boolean =
    commands.strapClock.askCore(strapSec, phoneSec, owner, 1) != null

internal fun WhoopClientAssembly.actOnStrapClock(answer: ClockAnswer?) {
    val clock = commands.strapClock
    when (answer) {
        null -> {
            log("Strap clock: the core gave no answer; the clock is left as it is")
            settleStrapClock(0, isKnown = false)
        }
        is ClockAnswer.NotRead -> if (answer.askAgain) readStrapClock() else {
            log("Strap clock: the strap did not say its time on this link; the clock is left as it is")
            settleStrapClock(0, isKnown = false)
        }
        ClockAnswer.Leave -> {
            if (clock.setThisLink) log("Strap clock: it agrees with the phone after it was set")
            // Also of an earlier link, which broke before the strap could say it.
            lastStrapClockSet(context, link.lastDeviceAddress)?.takeUnless { it.isConfirmed }?.let { keepClockSet(it.copy(isConfirmed = true)) }
            settleStrapClock(0)
        }
        is ClockAnswer.Set ->
            if (clock.setThisLink) {
                log("Strap clock: still ${apart(answer.differenceSec)} after it was set; not set again on this link")
                keepClockSet(clock.setBefore)
                settleStrapClock(answer.differenceSec)
            } else {
                setStrapClock(answer.differenceSec, byUser = false)
            }
        is ClockAnswer.AskFirst -> {
            settleStrapClock(answer.differenceSec)
            val choice = clockChoice()?.takeIf { it.coversDifference(answer.differenceSec) }
            when {
                clock.setThisLink -> {
                    log("Strap clock: still ${apart(answer.differenceSec)} after it was set; not set again on this link")
                    keepClockSet(clock.setBefore)
                }
                choice?.set == true -> setStrapClockAfterSync(answer.differenceSec)
                else -> {
                    log("Strap clock: ${apart(answer.differenceSec)}; " +
                        if (choice == null) "the user is asked before it is set" else "the user left it so")
                    clock.question.value = WhoopBleClient.ClockQuestion(answer.differenceSec, answer.words, leftSo = choice != null)
                }
            }
        }
    }
}

/** The user's answer to [StrapClockState.question]. It is kept for this strap, so a lost link or a restart does not ask again. */
internal fun WhoopClientAssembly.answerClockQuestion(set: Boolean) {
    handler.post {
        val asked = commands.strapClock.question.value ?: return@post
        commands.strapClock.question.value = if (set) null else asked.copy(leftSo = true)
        keepClockChoice(ClockChoice(set, asked.differenceSec))
        if (set) setStrapClockAfterSync(asked.differenceSec)
    }
}

/**
 * Records that are still on the strap carry the old clock. Once it is set, nothing says by how much they are off, so the
 * syncs of this link finish first: no sync at two looks in a row.
 */
private fun WhoopClientAssembly.setStrapClockAfterSync(differenceSec: Long, wasQuiet: Boolean = false) {
    runOnThisLink(CLOCK_SYNC_RECHECK_MS) {
        val quiet = history.backfillStarted && !history.backfilling
        when {
            commands.strapClock.setThisLink -> Unit
            quiet && wasQuiet -> setStrapClock(differenceSec, byUser = true)
            else -> setStrapClockAfterSync(differenceSec, quiet)
        }
    }
}

private fun WhoopClientAssembly.setStrapClock(differenceSec: Long, byUser: Boolean) {
    val clock = commands.strapClock
    clock.setThisLink = true
    val nowMs = System.currentTimeMillis()
    if (!BackgroundHealth.isAutoTimeOn(context)) log("Phone automatic time is off; the strap clock is set from the phone clock as it is")
    val before = lastStrapClockSet(context, link.lastDeviceAddress)
    // Before the command: nothing says afterwards that the clock was another one, and an alarm from before it has to go out again.
    keepClockSet(StrapClockSet(nowMs / 1000L, differenceSec, byUser))
    if (!clock.write { writeStrapClock(nowMs) }) {
        log("Strap clock: ${apart(differenceSec)}, and it could not be set")
        keepClockSet(before)
        settleStrapClock(differenceSec)
        return
    }
    log("Strap clock: it was ${apart(differenceSec)}; set to the phone's time" + if (byUser) ", as the user said" else "")
    clock.setBefore = before?.takeIf { it.isConfirmed }
    // For what has to be dated in between. Who asked for the strap's own word waits for it: nobody knows yet whether it took this.
    clock.settle(0, isKnown = true)
    clock.isReadDue = true
    lookAtStrapAlarm()
    runOnThisLink(CLOCK_READBACK_DELAY_MS) { readStrapClock() }
}

/**
 * A 4.0 gets both forms, with the same second in each: firmware 41.17 takes only the nine bytes and ignores the eight,
 * and newer firmware the other way round (#120). A 5/MG takes eight bytes with the part of a second.
 */
private fun WhoopClientAssembly.writeStrapClock(nowMs: Long): Boolean {
    if (link.connectedFamily == DeviceFamily.WHOOP5) {
        return send(CommandNumber.SET_CLOCK, SetClockPayload.withSubseconds(nowMs), withResponse = link.didBond)
    }
    val seconds = ByteArray(4) { (nowMs / 1000L shr (8 * it)).toByte() }
    val eight = send(CommandNumber.SET_CLOCK, seconds + ByteArray(4))
    return send(CommandNumber.SET_CLOCK, seconds + ByteArray(5)) || eight
}

private fun apart(differenceSec: Long) =
    "${kotlin.math.abs(differenceSec)} s ${if (differenceSec >= 0) "behind" else "ahead of"} the phone"

/** The clock of this link is settled, so what waits for it can go on. */
private fun WhoopClientAssembly.settleStrapClock(behindSec: Long, isKnown: Boolean = true) {
    val clock = commands.strapClock
    clock.settle(behindSec, isKnown)
    clock.waiting.toList().also { clock.waiting.clear() }.forEach { it(behindSec.takeIf { isKnown }) }
}

/**
 * [then] hears by how much the strap's clock is behind the phone's, and null when the strap says nothing. The strap is asked for it now, also
 * when it said its time on this link before: either clock can have been set since. On the looper.
 */
internal fun WhoopClientAssembly.withStrapClock(then: (behindSec: Long?) -> Unit) {
    val clock = commands.strapClock
    clock.waiting += then
    if (clock.awaited == null && !clock.isReadDue) {
        clock.timesAsked = 0
        readStrapClock()
    }
    runOnThisLink(ALARM_WAITS_FOR_CLOCK_MS) { if (clock.waiting.remove(then)) then(null) }
}

// MARK: - Kept for each strap, by its address

private fun clockKey(kind: String, address: String?) = address?.trim()?.takeIf { it.isNotEmpty() }?.let { "strap.$kind.${it.lowercase()}" }

/** When Goose last set the clock of the strap at [address]; null when it never did. */
internal fun lastStrapClockSet(context: Context, address: String?): StrapClockSet? =
    clockKey("clockSet", address)?.let { StrapClockSet.parse(NoopPrefs.of(context).getString(it, null)) }

/** On the disk before this returns: the strap keeps its new time also when the phone dies now, and nothing would say why. */
private fun WhoopClientAssembly.keepClockSet(set: StrapClockSet?) {
    val key = clockKey("clockSet", link.lastDeviceAddress) ?: return
    val isKept = NoopPrefs.of(context).edit().putString(key, set?.stored()).commit()
    if (!isKept) log("Strap clock: that it was set could not be kept")
}

private fun WhoopClientAssembly.clockChoice(): ClockChoice? =
    clockKey("clockChoice", link.lastDeviceAddress)?.let { ClockChoice.parse(NoopPrefs.of(context).getString(it, null)) }

private fun WhoopClientAssembly.keepClockChoice(choice: ClockChoice) {
    val key = clockKey("clockChoice", link.lastDeviceAddress) ?: return
    NoopPrefs.of(context).edit().putString(key, choice.stored()).commit()
}
