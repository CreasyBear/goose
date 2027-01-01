package com.noop.biohack.format

/** The mark in the chip. */
enum class GooseStrapMark { FilledGood, FilledMiddle, HollowRing, TurningRing }

/** What a tap on the state opens. */
enum class GooseStrapTap {
    StrapPage,

    /** Where Bluetooth is turned on. */
    Bluetooth,

    /** Where permission is given. */
    Permission,
    Pairing,
}

/** The presentation subset of the link verdict. The JVM formatter has no Android dependencies. */
enum class GooseLinkState { REVOKED, RADIO_OFF, DISCONNECTED, CONNECTING, SYNCING, READY }

/** What the phone knows about the strap right now. [worn] is null when the strap has not said. [battery] is a percent. */
data class GooseStrapFacts(
    val sample: Boolean,
    val paired: Boolean,
    val allowed: Boolean,
    val bluetoothOn: Boolean,
    val linked: Boolean,
    val ready: Boolean,
    val worn: Boolean?,
    val syncing: Boolean,
    val battery: Double?,
    val projectedLink: GooseLinkState? = null,
) {
    val link: GooseLinkState get() = projectedLink ?: when {
        !allowed -> GooseLinkState.REVOKED
        !bluetoothOn -> GooseLinkState.RADIO_OFF
        !linked -> GooseLinkState.DISCONNECTED
        !ready -> GooseLinkState.CONNECTING
        syncing -> GooseLinkState.SYNCING
        else -> GooseLinkState.READY
    }
}

/**
 * The one strap state and its nine names. The Swift twin is `GooseBiohack/Format/GooseStrapState.swift`; the
 * `strapState` rows of `Tools/parity_cases/format/goose_formatter.json` hold the two together.
 */
sealed interface GooseStrapState {
    data class Connected(val battery: Double?) : GooseStrapState
    data object Syncing : GooseStrapState
    data object Connecting : GooseStrapState

    /** Also a strap that is being looked for. */
    data object NotConnected : GooseStrapState
    data object OffWrist : GooseStrapState
    data object BluetoothOff : GooseStrapState
    data object NotAllowed : GooseStrapState
    data object NonePaired : GooseStrapState
    data object Sample : GooseStrapState

    val text: String
        get() = when (this) {
            is Connected ->
                if (battery != null && battery in 0.0..100.0) "Connected ${GooseFormatter.percent(battery).text}" else "Connected"
            Syncing -> "Syncing"
            Connecting -> "Connecting"
            NotConnected -> "Not connected"
            OffWrist -> "Off wrist"
            BluetoothOff -> "Bluetooth off"
            NotAllowed -> "Bluetooth not allowed"
            NonePaired -> "No strap paired"
            Sample -> "Sample data"
        }

    val mark: GooseStrapMark
        get() = when (this) {
            is Connected -> GooseStrapMark.FilledGood
            Syncing, Connecting -> GooseStrapMark.TurningRing
            NotConnected, NonePaired -> GooseStrapMark.HollowRing
            OffWrist, BluetoothOff, NotAllowed, Sample -> GooseStrapMark.FilledMiddle
        }

    val tapOpens: GooseStrapTap
        get() = when (this) {
            BluetoothOff -> GooseStrapTap.Bluetooth
            NotAllowed -> GooseStrapTap.Permission
            NonePaired -> GooseStrapTap.Pairing
            else -> GooseStrapTap.StrapPage
        }

    companion object {
        /** The first that is true wins. */
        fun resolve(facts: GooseStrapFacts): GooseStrapState = when {
            facts.sample -> Sample
            !facts.paired -> NonePaired
            facts.link == GooseLinkState.REVOKED -> NotAllowed
            facts.link == GooseLinkState.RADIO_OFF -> BluetoothOff
            facts.link == GooseLinkState.DISCONNECTED -> NotConnected
            facts.worn == false -> OffWrist
            facts.link == GooseLinkState.CONNECTING -> Connecting
            facts.link == GooseLinkState.SYNCING -> Syncing
            else -> Connected(facts.battery)
        }
    }
}
