package com.noop.biohack.format

import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

// The row "On the strap": what a page says about the wrist alarm. The Swift twin is `GooseStrapAlarm.swift`; the `strapAlarm` rows of
// `Tools/parity_cases/format/goose_formatter.json` hold the two together. `states.md`, "The wrist alarm", has the table of states.
//
// Nothing here decides anything about the alarm. The core does (`StrapAlarm`), and the states and doubts have its names.

/**
 * What the core says about the alarm of the strap in hand. Moments are seconds since 1970.
 *
 * [alarmSec] is the next moment the strap should buzz by the settings, null while the switch is off. [mayRingSec] is Goose's own alarm
 * that can still buzz on this strap, and [sentAtSec] is when Goose's last alarm went out. [isTriedAgain]: what the strap did not take
 * or did not answer is sent again without a tap. [isOneWithoutStrap]: one of the user's alarms waits, because nobody has said which strap it is
 * for. [state] can speak of another one.
 */
data class GooseStrapAlarm(
    val state: State,
    val alarmSec: Long?,
    val mayRingSec: Long?,
    val sentAtSec: Long?,
    val isReachable: Boolean,
    val isTriedAgain: Boolean,
    val isOneWithoutStrap: Boolean = false,
) {
    sealed interface State {
        data object Off : State

        /** A command is on its way, or the answer to it is awaited. */
        data object Working : State
        data class Set(val sec: Long) : State
        data class NotConfirmed(val doubt: Doubt) : State

        /** On, and out of reach. [holds] is the alarm that the strap last said it holds. */
        data class StrapAway(val holds: Long?) : State
        data object NeedsPermission : State
        data class ClockQuestion(val strapSec: Long, val phoneSec: Long) : State
        data class MaybeStillOnStrap(val sec: Long) : State

        /** Switched off, and the strap cannot say whose alarm it holds, so Goose clears nothing before the yes. */
        data class ClearQuestion(val sec: Long) : State

        /** The user said no to that question. */
        data class LeftOnStrap(val sec: Long) : State

        /** The wake time was set for another strap than the one in hand. */
        data object ForAnotherStrap : State

        /** Nobody has said which strap the wake time is for, so it is sent to none. */
        data object ForNoStrapYet : State

        /** The core gave no answer, or one that this version does not know. */
        data object NotKnown : State
    }

    sealed interface Doubt {
        data class StrapHolds(val sec: Long) : Doubt

        /** Null when the strap cannot say for when, or whose it is. */
        data class AnotherAlarm(val sec: Long?) : Doubt
        data object StrapHoldsNothing : Doubt
        data object Refused : Doubt
        data object AcceptedWithoutTime : Doubt
        data object AnswerNotReadable : Doubt
        data object NoAnswer : Doubt
        data object ClockNotRead : Doubt
        data object ClockNotSet : Doubt
    }
}

/**
 * [line] stands under the title of the row. With [needsLook] a middle dot stands before the value: the strap may stay silent, or buzz at
 * another time, or buzz although it is off. With [asks] the row is a link that opens the question.
 */
data class GooseStrapAlarmText(val value: String, val line: String?, val needsLook: Boolean = false, val asks: Boolean = false)

/**
 * `Wed 23 Dec, 07:00` over `It buzzes without the phone`, or what is wrong. Someone sleeps because of it, so it never says more than the
 * strap did, and never "On". [today] is the day that began at 04:00.
 */
fun GooseFormatter.strapAlarm(said: GooseStrapAlarm, now: Long, zone: ZoneId, today: LocalDate): GooseStrapAlarmText {
    val text = ofThisStrap(said, now, zone, today)
    if (!said.isOneWithoutStrap || said.state == GooseStrapAlarm.State.ForNoStrapYet) return text
    return text.copy(line = text.line?.let { "$it. " }.orEmpty() + "Another alarm $WAITS_FOR_ITS_STRAP", needsLook = true, asks = true)
}

private const val WAITS_FOR_ITS_STRAP = "waits, because Goose does not know which strap it is for"

private fun GooseFormatter.ofThisStrap(said: GooseStrapAlarm, now: Long, zone: ZoneId, today: LocalDate): GooseStrapAlarmText {
    fun at(sec: Long): String = dateTime(sec, zone, today)

    /** An alarm is set to the minute. */
    fun isSame(one: Long, other: Long?): Boolean = other != null && abs(other - one) < 60

    /** The core leaves an alarm alone for two minutes after its time. A word about one from before that is old. */
    fun isOver(sec: Long): Boolean = now >= sec + 120

    val notKnown = GooseStrapAlarmText("Not known", "Goose cannot say which alarm is on the strap", needsLook = true)
    val isSoon = said.isReachable && said.isTriedAgain
    val sentAgain = if (isSoon) "It is sent again soon" else "It is sent again when the strap connects"
    val mayRing = said.mayRingSec?.takeUnless { isOver(it) }
    val older = mayRing?.takeUnless { isSame(it, said.alarmSec) }

    /** The alarm that was asked for is not there. An older one of Goose's that can still buzz is named. */
    fun missing(line: String, asks: Boolean = false) =
        GooseStrapAlarmText(older?.let { "Still ${at(it)}" } ?: "Not on the strap", line, needsLook = true, asks = asks)

    fun notConfirmed(then: String) =
        GooseStrapAlarmText("Not confirmed", said.sentAtSec?.let { "Sent ${at(it)}. " }.orEmpty() + then, needsLook = true)

    /** [sec] is on the strap, as far as anybody knows. */
    fun isThere(sec: Long?, line: String) = if (sec == null || isOver(sec)) notKnown else GooseStrapAlarmText(at(sec), line)

    /** Switched off. */
    fun canBuzz(sec: Long, line: String, asks: Boolean = false) =
        if (isOver(sec)) notKnown else GooseStrapAlarmText("Can still buzz", line, needsLook = true, asks = asks)

    fun doubted(doubt: GooseStrapAlarm.Doubt): GooseStrapAlarmText = when (doubt) {
        is GooseStrapAlarm.Doubt.StrapHolds ->
            if (isOver(doubt.sec)) notKnown
            else GooseStrapAlarmText(
                "Still ${at(doubt.sec)}", if (isSoon) "The change is sent again soon" else "The change is sent when the strap connects",
                needsLook = true,
            )
        is GooseStrapAlarm.Doubt.AnotherAlarm ->
            if (doubt.sec == null) missing("Goose has to ask you first", asks = true)
            else GooseStrapAlarmText(
                "Not on the strap", "It holds one for ${at(doubt.sec)} that is not from Goose. Goose leaves it there", needsLook = true,
            )
        GooseStrapAlarm.Doubt.StrapHoldsNothing -> GooseStrapAlarmText(
            "Not on the strap",
            if (said.isTriedAgain) "The strap did not keep it. $sentAgain" else "The strap no longer has it. Set the wake time again to send it",
            needsLook = true,
        )
        GooseStrapAlarm.Doubt.Refused -> missing("The strap did not take it. $sentAgain")
        GooseStrapAlarm.Doubt.AcceptedWithoutTime -> isThere(said.alarmSec, "The strap took it. It cannot say which alarm it holds")
        GooseStrapAlarm.Doubt.AnswerNotReadable, GooseStrapAlarm.Doubt.NoAnswer -> notConfirmed("The strap has not confirmed it")
        GooseStrapAlarm.Doubt.ClockNotRead ->
            missing("The strap did not say its time. It is asked again ${if (isSoon) "soon" else "when the strap connects"}")
        GooseStrapAlarm.Doubt.ClockNotSet -> missing("The strap's clock is wrong and could not be set")
    }

    return when (val state = said.state) {
        GooseStrapAlarm.State.Off -> GooseStrapAlarmText("Off", null)
        GooseStrapAlarm.State.Working -> GooseStrapAlarmText(if (said.alarmSec == null) "Being cleared" else "Being set", null)
        is GooseStrapAlarm.State.Set -> isThere(state.sec, "It buzzes without the phone")
        is GooseStrapAlarm.State.StrapAway -> when {
            state.holds != null && isSame(state.holds, said.alarmSec) -> isThere(state.holds, "The strap had it when it was last asked")
            older != null -> missing("The change is sent when the strap connects")
            mayRing != null -> notConfirmed("The strap is asked again when it connects")
            else -> missing("It is sent when the strap connects")
        }
        GooseStrapAlarm.State.NeedsPermission -> missing("Goose has to ask you first", asks = true)
        is GooseStrapAlarm.State.ClockQuestion -> {
            val off = duration(minutes = abs(state.phoneSec - state.strapSec) / 60.0).text
            missing("The strap's clock is $off off. Say on the Strap page if Goose may set it")
        }
        is GooseStrapAlarm.State.NotConfirmed -> doubted(state.doubt)
        is GooseStrapAlarm.State.MaybeStillOnStrap -> canBuzz(
            state.sec, "The strap may still have ${at(state.sec)}. It is cleared ${if (isSoon) "again soon" else "when the strap connects"}",
        )
        is GooseStrapAlarm.State.ClearQuestion -> canBuzz(state.sec, "Goose has to ask you before it clears ${at(state.sec)}", asks = true)
        is GooseStrapAlarm.State.LeftOnStrap -> canBuzz(state.sec, "The strap may still have ${at(state.sec)}")
        GooseStrapAlarm.State.ForAnotherStrap ->
            GooseStrapAlarmText("Set for another strap", "Set the wake time again to have it on this one", needsLook = true)
        GooseStrapAlarm.State.ForNoStrapYet -> missing("The alarm $WAITS_FOR_ITS_STRAP", asks = true)
        GooseStrapAlarm.State.NotKnown -> notKnown
    }
}
