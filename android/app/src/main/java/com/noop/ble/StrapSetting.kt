package com.noop.ble

import android.content.Context
import com.noop.prefs.NoopPrefs
import com.noop.protocol.StrapSharing

/**
 * A setting that is stored on the strap and has a switch in Goose. One rule for all of them: **the switch shows what the
 * strap confirmed.** What the user asked for is a wish. It is on the disk before anything is sent, shows as waiting, and is
 * sent again at each connect until the strap has answered.
 */
internal enum class StrapSetting(val key: String) {
    /** The strap puts its heart rate into what it sends to everyone around it. */
    BROADCAST("broadcast"),

    /** The standard heart-rate service, which a connected device reads. On a WHOOP 4.0 it is the broadcast as well. */
    HR_SERVICE("hrService"),
}

/** How far a wish has got: still on the phone, handed to Bluetooth, or answered by the strap without saying what it has now. */
internal enum class WishState { WAITING, SENT, ANSWERED }

/**
 * What is known of one setting of one strap. [said] is the strap's own last word, null while it has said nothing.
 *
 * The last three are about the heart-rate service, which the broadcast can switch on too: [chosen] is what the user last
 * asked for by its own switch, null when they never did. While [lent] it is on for the broadcast, and [before] is what the
 * strap had said until then.
 */
internal data class BroadcastLease(
    val strap: String, val prior: Boolean?, val ownerRevision: Long, val requestedValue: Boolean,
)

internal data class StrapSettingState(
    val said: Boolean? = null,
    val saidAtMs: Long = 0L,
    val wish: Boolean? = null,
    val got: WishState = WishState.WAITING,
    val chosen: Boolean? = null,
    val lent: Boolean = false,
    val before: Boolean? = null,
    val revision: Long = 0,
    val lease: BroadcastLease? = null,
    val restoring: Boolean = false,
) {
    /**
     * A tap. A wish that never left the phone is taken back by asking for what the strap has. In every other case it is asked
     * of the strap, because nobody knows what of the wish before it arrived.
     */
    fun asked(on: Boolean): StrapSettingState =
        if (wish != null && got == WishState.WAITING && said == on) copy(wish = null)
        else copy(wish = on, got = WishState.WAITING)

    /** A tap on its own switch. From then on it is the user's, and no longer the broadcast's to give back. */
    fun chosenByUser(on: Boolean) = asked(on).copy(
        chosen = on, lent = false, before = null, revision = revision + 1, lease = null, restoring = false,
    )

    fun ownsLease(strap: String): Boolean = lent && lease?.let {
        it.strap.equals(strap, true) && it.ownerRevision == revision && it.requestedValue
    } == true

    fun lentToBroadcast(strap: String = ""): StrapSettingState {
        if (lent || said == true && wish != false || wish == true && chosen == true) return this
        val prior = chosen ?: false.takeIf { wish == false } ?: said
        return asked(true).copy(lent = true, before = prior, revision = revision + 1,
            lease = BroadcastLease(strap, prior, revision + 1, true))
    }

    // Unknown is unresolved. Only a subsequent report matching the restoration can retire the lease.
    fun givenBack(strap: String = ""): StrapSettingState {
        if (!ownsLease(strap)) return this
        val prior = lease?.prior ?: return copy(wish = null, restoring = true)
        return copy(wish = prior.takeUnless { said == prior && wish == null }, got = WishState.WAITING, restoring = true)
    }

    fun heard(on: Boolean, atMs: Long, strap: String = ""): StrapSettingState {
        val heard = copy(said = on, saidAtMs = atMs, wish = wish.takeIf { it != on })
        return if (restoring && ownsLease(strap) && lease?.prior == on)
            heard.copy(lent = false, before = null, lease = null, restoring = false)
        else heard
    }

    /** Whether the next connect sends the wish. */
    val isOwed: Boolean get() = wish != null && got != WishState.ANSWERED

    fun stored() = "$said|$saidAtMs|$wish|$got|$chosen|$lent|$before|$revision|${lease?.strap.orEmpty()}|${lease?.ownerRevision}|${lease?.requestedValue}|$restoring"

    companion object {
        fun parse(stored: String?): StrapSettingState? {
            val parts = stored?.split("|")?.takeIf { it.size >= 4 } ?: return null
            return StrapSettingState(
                said = parts[0].toBooleanStrictOrNull(), saidAtMs = parts[1].toLongOrNull() ?: 0L,
                wish = parts[2].toBooleanStrictOrNull(), got = WishState.entries.firstOrNull { it.name == parts[3] } ?: WishState.WAITING,
                chosen = parts.getOrNull(4)?.toBooleanStrictOrNull(), lent = parts.getOrNull(5) == "true",
                before = parts.getOrNull(6)?.toBooleanStrictOrNull(),
                revision = parts.getOrNull(7)?.toLongOrNull() ?: 0L,
                lease = parts.getOrNull(9)?.toLongOrNull()?.let { owner ->
                    BroadcastLease(parts[8], parts[6].toBooleanStrictOrNull(), owner, parts.getOrNull(10) == "true")
                },
                restoring = parts.getOrNull(11) == "true",
            )
        }
    }
}

private const val SETTING = "strap.setting."

private fun settingKey(setting: StrapSetting, strap: String) = "$SETTING${setting.key}.${strap.trim().lowercase()}"

/** What is kept for [setting] of the strap at the address [strap]; empty when nothing is. */
internal fun strapSettingOf(context: Context, setting: StrapSetting, strap: String?): StrapSettingState =
    strap?.takeIf { it.isNotBlank() }?.let { StrapSettingState.parse(NoopPrefs.of(context).getString(settingKey(setting, it), null)) }
        ?: StrapSettingState()

/** The strap a tap is about: the one on the link, else the chosen one. By its address, or by its id while nobody knows one. */
internal fun WhoopClientAssembly.settingStrap(): String = strapInHand() ?: linkedStrapId()

internal fun WhoopClientAssembly.strapSetting(setting: StrapSetting): StrapSettingState {
    val prefs = NoopPrefs.of(context)
    // What was asked while nobody knew the strap's address stands under its id.
    for (strap in listOf(settingStrap(), linkedStrapId())) {
        StrapSettingState.parse(prefs.getString(settingKey(setting, strap), null))?.let { return it }
    }
    // Before it was kept for each strap there was one stored switch, and the id of the strap that an "off" waited for.
    val movedOver = prefs.all.keys.any { it.startsWith("$SETTING${setting.key}.") }
    val (oldOff, oldSwitch) = when (setting) {
        StrapSetting.BROADCAST -> "ble.sharingPendingOffDeviceId" to puffinExperiment.broadcastHr
        StrapSetting.HR_SERVICE -> "ble.hrServicePendingOffDeviceId" to puffinExperiment.standardHrService
    }
    return when {
        StrapSharing.pendingApplies(prefs.getString(oldOff, null), linkedStrapId()) -> StrapSettingState(wish = false, chosen = false)
        oldSwitch && !movedOver -> StrapSettingState(wish = true, got = WishState.ANSWERED)
        else -> StrapSettingState()
    }
}

/** False when the phone could not write it. What Goose knows until it is closed is right all the same. */
internal fun WhoopClientAssembly.keepStrapSetting(setting: StrapSetting, state: StrapSettingState): Boolean =
    NoopPrefs.of(context).edit().putString(settingKey(setting, settingStrap()), state.stored()).commit()

/** A switch for something that is stored on the strap. [on] is what the strap confirmed, [note] what is on its way. */
data class StrapSwitch(val on: Boolean, val note: String? = null, val wish: Boolean? = null) {
    /** What a tap on it asks for. While something waits, a tap takes that back. */
    val tapped: Boolean get() = !(wish ?: on)
}

/**
 * [why] is the reason a wish did not go out just now, and [lost] says that the phone could not keep it. [unread] says that
 * the strap was asked what it has and did not say it, so what is shown can be old.
 */
internal fun strapSwitchOf(state: StrapSettingState, why: String?, lost: Boolean, unread: Boolean = false): StrapSwitch {
    val wish = state.wish?.let { if (it) "On" else "Off" }
    val note = when {
        wish == null -> when {
            lost -> "The phone could not save this."
            state.said == null -> "The strap has not said whether this is on."
            unread -> "The strap did not say whether this is on now. Shown is what it said before."
            else -> null
        }
        state.got == WishState.WAITING -> "$wish waits: ${why ?: "it goes out when the strap connects"}."
        state.got == WishState.SENT -> "$wish was sent. The strap has not answered."
        else -> "$wish was sent. The strap has not confirmed it."
    }
    val unkept = " The phone could not save it, so it is lost if Goose closes first.".takeIf { lost && state.isOwed }.orEmpty()
    return StrapSwitch(state.said == true, note?.plus(unkept), state.wish)
}
