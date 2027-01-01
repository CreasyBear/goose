package com.noop.ble

/**
 * Pure immutable state reducer for bond-watchdog escalation, bond/handshake readiness, and
 * connection-priority state (`#50`, `#477`, `#971`).
 *
 * Replaces scattered `@Volatile` booleans (`didBond`, `connectHandshakeDone`,
 * `connectionPriorityEnabled`, `rawCapturePriorityApplied`) with deterministic immutable state
 * transitions. Module-internal in `:ble-link`; exposed through [com.noop.ble.link.LinkController].
 */
internal data class BondWatchdogState(
    val didBond: Boolean = false,
    val connectHandshakeDone: Boolean = false,
    val connectionPriorityEnabled: Boolean = false,
    val rawCapturePriorityApplied: Boolean = false,
    val consecutiveBounces: Int = 0,
    val attributableBounces: Int = 0,
    val gaveUp: Boolean = false,
) {
    val unattributableBounces: Int get() = consecutiveBounces - attributableBounces

    fun shouldStopBouncingWithoutCommandChannel(giveUpThreshold: Int = DEFAULT_GIVE_UP_THRESHOLD): Boolean =
        unattributableBounces >= giveUpThreshold

    companion object {
        const val DEFAULT_GIVE_UP_THRESHOLD = 4
    }
}

internal sealed class BondWatchdogEvent {
    data class LinkSettled(val didBond: Boolean, val connectHandshakeDone: Boolean) : BondWatchdogEvent()
    data class SetDidBond(val value: Boolean) : BondWatchdogEvent()
    data class SetConnectHandshakeDone(val value: Boolean) : BondWatchdogEvent()
    data class SetConnectionPriorityEnabled(val value: Boolean) : BondWatchdogEvent()
    data class SetRawCapturePriorityApplied(val value: Boolean) : BondWatchdogEvent()
    data class RecordBounce(
        val attributable: Boolean,
        val giveUpThreshold: Int = BondWatchdogState.DEFAULT_GIVE_UP_THRESHOLD,
    ) : BondWatchdogEvent()
    object ResetWatchdog : BondWatchdogEvent()
    object ResetForLink : BondWatchdogEvent()
}

internal data class BondWatchdogStepResult(
    val state: BondWatchdogState,
    val newlyGaveUp: Boolean = false,
)

internal object BondWatchdogStateMachine {

    fun step(state: BondWatchdogState, event: BondWatchdogEvent): BondWatchdogStepResult = when (event) {
        is BondWatchdogEvent.LinkSettled -> BondWatchdogStepResult(
            state.copy(didBond = event.didBond, connectHandshakeDone = event.connectHandshakeDone),
        )
        is BondWatchdogEvent.SetDidBond -> BondWatchdogStepResult(
            state.copy(didBond = event.value),
        )
        is BondWatchdogEvent.SetConnectHandshakeDone -> BondWatchdogStepResult(
            state.copy(connectHandshakeDone = event.value),
        )
        is BondWatchdogEvent.SetConnectionPriorityEnabled -> BondWatchdogStepResult(
            state.copy(connectionPriorityEnabled = event.value),
        )
        is BondWatchdogEvent.SetRawCapturePriorityApplied -> BondWatchdogStepResult(
            state.copy(rawCapturePriorityApplied = event.value),
        )
        is BondWatchdogEvent.RecordBounce -> {
            val nextConsecutive = state.consecutiveBounces + 1
            if (!event.attributable) {
                BondWatchdogStepResult(
                    state = state.copy(consecutiveBounces = nextConsecutive),
                    newlyGaveUp = false,
                )
            } else {
                val nextAttributable = state.attributableBounces + 1
                val tripsGiveUp = !state.gaveUp && nextAttributable >= event.giveUpThreshold
                BondWatchdogStepResult(
                    state = state.copy(
                        consecutiveBounces = nextConsecutive,
                        attributableBounces = nextAttributable,
                        gaveUp = state.gaveUp || tripsGiveUp,
                    ),
                    newlyGaveUp = tripsGiveUp,
                )
            }
        }
        BondWatchdogEvent.ResetWatchdog -> BondWatchdogStepResult(
            state.copy(consecutiveBounces = 0, attributableBounces = 0, gaveUp = false),
        )
        BondWatchdogEvent.ResetForLink -> BondWatchdogStepResult(
            state.copy(
                didBond = false,
                connectHandshakeDone = false,
                rawCapturePriorityApplied = false,
            ),
        )
    }
}
