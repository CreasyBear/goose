package com.noop.ui.device

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.bothClocks
import com.noop.ble.LiveState
import com.noop.ble.WhoopBleClient
import com.noop.ble.control.StrapOperationalTruth
import com.noop.domain.GooseSessionClocks
import com.noop.core.CoreUserInputs
import com.noop.protocol.DataRangeReply.ClockValidity
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseSheetAsk
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetQuestion
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// What the Strap page and the page of the paired devices share: the link, the one card and the question over a page.

/** What the two pages need of the link. [LiveState] changes with every heart beat, and this does not. */
@Immutable
internal data class StrapLinkFacts(
    val connected: Boolean,
    /** Goose looks for a strap, or holds on to one. Both can be stopped. */
    val scanning: Boolean,
    val bonded: Boolean,
    val isSecure: Boolean,
    val charging: Boolean,
    /** In whole percent, as this link said it. */
    val battery: Double?,
    val firmware: String?,
    val refusesPairing: Boolean,
    /** The strap's newest record, when it says which that is. */
    val newestOnStrap: Long?,
    /** It holds newer records than this phone. */
    val isBehind: Boolean,
    /** What held the last sync back, in the words of the core. */
    val syncProblem: String?,
    /** What the core did with old records. It is no fault. */
    val historyNote: String?,
    /** True when the core holds a persisted `strap_asked_*` sync hold for the active strap. */
    val hasPersistedSyncHold: Boolean = false,
) {
    companion object {
        fun from(live: LiveState): StrapLinkFacts {
            val range = live.backlogAtConnect
            return StrapLinkFacts(
                connected = live.connected, scanning = live.scanning, bonded = live.bonded, isSecure = live.encryptedBond,
                charging = live.charging == true, battery = live.batteryNow?.roundToInt()?.toDouble(), firmware = live.strapFirmware,
                refusesPairing = live.pairingHint != null || live.reconnectGuide != null,
                newestOnStrap = range?.newestUnix?.takeIf { it > 0 && range.newestValidity == ClockValidity.VALID },
                isBehind = live.historyPendingSync, syncProblem = live.lastSyncError, historyNote = live.historyNote,
                hasPersistedSyncHold = live.hasPersistedSyncHold,
            )
        }
    }
}

@Composable
internal fun rememberStrapLink(viewModel: AppViewModel): StrapLinkFacts {
    val first = remember(viewModel) { StrapLinkFacts.from(viewModel.live.value) }
    val link by remember(viewModel) { viewModel.live.map(StrapLinkFacts::from).distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = first)
    return link
}

/** Whether [write] went through. The store that has to be opened again stops a write as if it were cancelled, and that is one that failed. */
internal suspend fun wentThrough(write: suspend () -> Unit): Boolean = try {
    write()
    true
} catch (stopped: CancellationException) {
    if (stopped !is CoreUserInputs.RestartRequired) throw stopped
    false
} catch (_: Exception) {
    false
}

/** The time now, read again every half minute, so words about "when" do not grow old on an open page. */
@Composable
internal fun rememberPageClock(): Long {
    val now by produceState(GooseSessionClocks.current().nowSec()) {
        while (true) {
            delay(30_000)
            value = GooseSessionClocks.current().nowSec()
        }
    }
    return now
}

/** Whether [StrapCard] has something to say, so that a page leaves its place out when not. */
internal fun strapNeedsUser(state: GooseStrapState, link: StrapLinkFacts, clock: WhoopBleClient.ClockQuestion?): Boolean =
    state == GooseStrapState.NotAllowed || state == GooseStrapState.BluetoothOff || link.refusesPairing || (clock != null && !clock.leftSo)

/** What the user has to do about the strap, one thing at most. Without Bluetooth nothing else can be put right, so that comes first. */
@Composable
internal fun StrapCard(
    state: GooseStrapState,
    link: StrapLinkFacts,
    clock: WhoopBleClient.ClockQuestion?,
    now: Long,
    zone: ZoneId,
    today: LocalDate,
    viewModel: AppViewModel,
    connect: () -> Unit,
) {
    when {
        state == GooseStrapState.NotAllowed -> GooseCard(
            title = "Bluetooth not allowed", lines = listOf("Goose reaches the strap over Bluetooth. Allow it in Settings."),
            buttons = listOf(settingsButton { viewModel.performOperationalAction(StrapOperationalTruth.Action.PERMISSIONS) }),
        )
        state == GooseStrapState.BluetoothOff -> GooseCard(
            title = "Bluetooth off", lines = listOf("Goose reaches the strap over Bluetooth. Turn it on in Settings."),
            buttons = listOf(settingsButton { viewModel.performOperationalAction(StrapOperationalTruth.Action.BLUETOOTH) }),
        )
        link.refusesPairing -> GooseCard(
            title = "The strap does not pair",
            lines = listOf(
                "Close the WHOOP app, and forget the strap in the phone's Bluetooth settings.",
                "Tap the strap until its lights flash blue, then connect it here.",
            ),
            buttons = listOf(GooseSheetButton(GooseAction("Connect strap", run = connect), GooseButtonKind.Main)),
        )
        clock != null && !clock.leftSo -> GooseCard(
            title = clock.words.title, lines = clockLines(clock, now, zone, today),
            buttons = listOf(
                GooseSheetButton(GooseAction(clock.words.keepLabel) { viewModel.answerClockQuestion(false) }, GooseButtonKind.Secondary),
                GooseSheetButton(GooseAction(clock.words.setLabel) { viewModel.answerClockQuestion(true) }, GooseButtonKind.Main),
            ),
            modifier = Modifier.testTag("strap.clockQuestion"),
        )
    }
}

private fun settingsButton(run: () -> Unit) = GooseSheetButton(GooseAction("Open Settings", run = run), GooseButtonKind.Main)

/** What both clocks say now, and the core's words about the difference. */
internal fun clockLines(clock: WhoopBleClient.ClockQuestion, now: Long, zone: ZoneId, today: LocalDate): List<String> =
    listOf(GooseFormatter.bothClocks(strap = now - clock.differenceSec, phone = now, zone = zone, today = today), clock.words.body)

/** As a sheet dims what stands above its question. */
private const val DIMMED = 0.6f

/** As in a sheet: the second tap of two must not answer. */
private const val SECOND_TAP_MS = 350L

/**
 * [page], and over it what it asks. The question comes up from the bottom, and nothing under it can be tapped until it is answered. Back
 * gives the answer that loses nothing.
 */
@Composable
internal fun GooseQuestionOver(question: GooseSheetQuestion?, page: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        Box(if (question == null) Modifier.fillMaxSize() else Modifier.fillMaxSize().alpha(DIMMED).clearAndSetSemantics {}) { page() }
        if (question != null) {
            var isSettled by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(SECOND_TAP_MS)
                isSettled = true
            }
            BackHandler { question.safe?.let { it.run() } }
            Box(Modifier.matchParentSize().takesTaps())
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                GooseSheetAsk(question, under = Modifier.navigationBarsPadding())
                if (!isSettled) Box(Modifier.matchParentSize().takesTaps())
            }
        }
    }
}

private fun Modifier.takesTaps(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
}
