package com.noop.ui.device

import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.BatteryEstimator
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.batteryCharged
import com.noop.biohack.format.batteryRate
import com.noop.biohack.format.batteryUnit
import com.noop.biohack.format.clockSet
import com.noop.biohack.format.count
import com.noop.biohack.format.forgetStrapQuestion
import com.noop.biohack.format.rawRecordingGoesOn
import com.noop.biohack.format.since
import com.noop.biohack.format.tellStrap
import com.noop.biohack.format.tellStrapButton
import com.noop.biohack.format.tellStrapCost
import com.noop.biohack.format.tellStrapNotOffered
import com.noop.biohack.format.tellStrapNow
import com.noop.biohack.format.tellStrapQuestion
import com.noop.ble.StrapClockSet
import com.noop.ble.StrapResume
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopConnectionService
import com.noop.ble.lastStrapClockSet
import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.core.CoreReaderState
import com.noop.data.PairedDeviceRow
import com.noop.domain.CompanionTone
import com.noop.domain.GooseSessionClocks
import com.noop.domain.GooseLogic
import com.noop.domain.StrapCompanionReadout
import com.noop.domain.displayName
import com.noop.domain.logicalDay
import com.noop.prefs.NoopPrefs
import com.noop.prefs.StrapMemoryChoice
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.blePermissions
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseDayLine
import com.noop.ui.designsystem.components.GooseDayLineHeight
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.presenter.ToolsAndMorePresenter
import com.noop.ui.rememberRequestScan
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What this phone has of the strap in use. In the sample it is the sample person's. */
@Immutable
internal data class StrapReads(
    val device: PairedDeviceRow?,
    /** How many devices are paired, this one too. */
    val paired: Int,
    val charges: List<StrapCharge>,
    /** The newest heart rate of it on this phone. */
    val newestHere: Long?,
    /** Null when the recordings could not be counted. */
    val ecg: Int?,
    /** What it said of itself at its last connection. */
    val lastLink: LinkLedgerRecord?,
    /** What Goose kept about its syncs and connections, and had to put aside. */
    val damaged: List<DamagedRecord> = emptyList(),
) {
    /** What a full charge of this kind of strap usually lasts, for as long as its own use says nothing. */
    val ratedHours: Double
        get() = if (device?.model?.contains("4.0") == true) BatteryEstimator.ratedLifeHoursWhoop4 else BatteryEstimator.ratedLifeHoursWhoop5

    /** From when to when the strap has something that is not here. Null when it holds nothing newer, or did not say so. */
    fun waits(newestOnStrap: Long?): LongRange? =
        if (newestOnStrap == null || newestHere == null || newestOnStrap <= newestHere) null else newestHere..newestOnStrap
}

/** Where the rows of the Strap page lead. */
internal class StrapPageActions(
    val back: () -> Unit,
    val openDevices: () -> Unit,
    val openWristAlerts: (() -> Unit)?,
    val openDiagnostics: (() -> Unit)?,
    val openDataSources: () -> Unit,
    val openEcg: () -> Unit,
)

/** What waits for the user's answer, over the page. */
private enum class StrapAsks { Forget, Settings, Clock, HistoryAck }

internal const val STRAP_MEMORY_CARD_TAG = "strap.memory.card"
internal const val STRAP_HISTORY_ACK_ROW_TAG = "strap.historyAck"
internal const val STRAP_CLEAR_STUCK_HOLD_BUTTON_TAG = "strap.clearStuckSyncHold"
internal const val STRAP_CLEAR_STUCK_HOLD_CONFIRM_TAG = "strap.clearStuckSyncHold.confirm"
internal const val STRAP_CLEAR_STUCK_HOLD_CANCEL_TAG = "strap.clearStuckSyncHold.cancel"
internal const val FORGET_STRAP_ALARM_WARNING =
    "Forgetting the strap does not clear an alarm already on it. It may still buzz."

/**
 * Strap: its charge and how long that lasts, what was read from it, what it is, and the way to disconnect or forget it. The twin of
 * `StrapHubAndDevicesScreen.swift`. Straps are paired and changed on [GooseDevicesScreen], which the iPhone does not have yet.
 *
 * The state is the one of every header. In the sample the page shows the sample person's strap, which has no link: what would reach the
 * real one is there and does nothing.
 *
 * While [NoopPrefs.historyAckOffered] is true, the page asks whether Goose may tell the strap what is saved (default No) and lets the
 * wearer change that answer under Strap settings.
 */
@Composable
fun GooseStrapHubScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenWristAlerts: (() -> Unit)? = null,
    onOpenDiagnostics: (() -> Unit)? = null,
    onOpenDataSources: () -> Unit = {},
    onOpenEcg: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isSample = inSample()
    val actions = StrapPageActions(
        onBack, onOpenDevices, onOpenWristAlerts, onOpenDiagnostics, onOpenDataSources, onOpenEcg,
    )
    val now = rememberPageClock()
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    val zone = remember(resumes) { GooseSessionClocks.current().zone }
    val today = remember(now, zone) { logicalDay(Instant.ofEpochSecond(now), zone) }

    val chrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val state = if (isSample) GooseStrapState.NotConnected else chrome.state(sample = false)
    val link = rememberStrapLink(viewModel)
    val clock by viewModel.clockQuestion.collectAsStateWithLifecycle()
    val connect = rememberRequestScan { viewModel.connect() }

    val devicesChanged by viewModel.devicesChanged.collectAsStateWithLifecycle()
    val stored by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val identity by viewModel.ble.linkIdentityRevision.collectAsStateWithLifecycle()
    var reads by remember(isSample, identity, devicesChanged) { mutableStateOf<StrapReads?>(null) }
    var notRead by remember { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }
    LaunchedEffect(isSample, devicesChanged, stored, identity, link.connected, link.isBehind, resumes, tries) {
        if (!isSample) viewModel.refreshPersistedSyncHold()
        val next = ToolsAndMorePresenter.loadStrap(context.applicationContext, viewModel, isSample, now)
        notRead = next == null
        reads = next
    }

    var asks by rememberSaveable { mutableStateOf<StrapAsks?>(null) }
    var confirmClearSyncHold by rememberSaveable { mutableStateOf(false) }
    var clearingSyncHold by remember { mutableStateOf(false) }
    var notForgotten by remember { mutableStateOf(false) }
    val strapMemory = rememberStrapMemoryChoice()
    // The list first and then the link, in one go: a strap that is still in the list would be connected again. Its days stay.
    fun forget() {
        val device = reads?.device ?: return
        if (isSample) return
        notForgotten = false
        scope.launch {
            notForgotten = !wentThrough { viewModel.archivePairedDevice(device.id) }
            tries++
        }
    }

    val header = GooseHeader(title = "Strap", back = GooseAction("Back", run = onBack), trailing = GooseHeaderTrailing.Strap(state))
    val card: (@Composable () -> Unit)? = when {
        isSample -> null
        strapNeedsUser(state, link, clock) -> ({ StrapCard(state, link, clock, now, zone, today, viewModel, connect) })
        state != GooseStrapState.NonePaired && NoopPrefs.historyAckOffered && strapMemory == StrapMemoryChoice.NOT_ASKED ->
            ({ StrapMemoryPromptCard() })
        else -> null
    }
    val question = when (asks) {
        null -> null
        StrapAsks.Forget -> forgetQuestion(reads?.device?.let(::displayName), forget = ::forget) { asks = null }
        StrapAsks.Settings -> settingsQuestion(turnOn = { NoopPrefs.setStrapSettingWritesEnabled(context, true) }) { asks = null }
        StrapAsks.Clock -> clock?.let { clockQuestionAgain(it, now, zone, today, viewModel::answerClockQuestion) { asks = null } }
        StrapAsks.HistoryAck -> historyAckQuestion(
            answer = { if (!isSample && !NoopPrefs.isSampleContext(context)) NoopPrefs.setHistoryAckEnabled(context, it) },
        ) { asks = null }
    }

    if (state == GooseStrapState.NonePaired) {
        val allowed = remember(resumes) {
            blePermissions().all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        }
        GooseQuestionOver(question) {
            NoStrapPage(
                header = header,
                card = card,
                actions = actions,
                isBluetoothAllowed = allowed,
                switches = if (NoopPrefs.historyAckOffered) {
                    listOf(GooseSection("Strap settings") { TellStrapSettingRow { asks = StrapAsks.HistoryAck } })
                } else emptyList(),
            )
        }
        return
    }

    var showsMotion by remember(isSample) { mutableStateOf(false) }
    val isLive = link.connected && !isSample
    val charging = isLive && link.charging
    val source = reads
    var timeline by remember(isSample, identity, source, charging) { mutableStateOf<StrapBattery?>(null) }
    LaunchedEffect(isSample, identity, source, charging, now) {
        timeline = source?.let {
            withContext(Dispatchers.Default) { StrapBattery.of(it.charges, it.ratedHours, now, charging) }
        }
    }
    GooseQuestionOver(question) {
        val battery = timeline
        // The link's own word comes before the last one that was stored.
        val level = link.battery.takeIf { link.connected && !isSample } ?: battery?.level
        GooseDetailPage(
            header = header,
            modifier = Modifier.testTag("screen.strapHubAndDevices"),
            card = card,
            figure = {
                GooseFigure(
                    shown = when {
                        level != null -> GooseShown.Value(GooseFormatter.percent(level))
                        reads != null -> GooseShown.Missing(GooseMissing.NotKnown)
                        notRead -> GooseShown.Missing(GooseMissing.NotLoaded)
                        else -> GooseShown.Loading
                    },
                    size = GooseFigureSize.Large,
                    supporting = battery?.let { beside(it, isLive, link.charging, zone, today) },
                )
            },
            stateLine = when {
                notRead -> ({ GooseProblemLine("Goose could not read what it has of the strap.", retry = GooseAction("Try again") { tries++ }) })
                isLive && link.charging -> ({ GooseText("Charging", GooseType.Detail) })
                else -> null
            },
            history = if (battery == null) null else ({ BatteryPlot(battery, zone, today) }),
            parts = listOf(
                syncSection(
                    viewModel = viewModel,
                    link = link,
                    reads = reads,
                    lastSync = chrome.syncAtForStatus,
                    isSyncRead = chrome.isSyncRead,
                    isWorking = chrome.backfilling || chrome.analyzingHistory,
                    isSample = isSample,
                    now = now,
                    zone = zone,
                    today = today,
                    clearingSyncHold = clearingSyncHold,
                    onRequestClearHold = if (!isSample && link.hasPersistedSyncHold) ({ confirmClearSyncHold = true }) else null,
                ),
                thisStrap(
                    viewModel, link, reads, clock, isSample, now, zone, today, resumes, actions, connect,
                    askClock = { asks = StrapAsks.Clock }, openMotion = { showsMotion = true },
                ),
            ),
            switches = listOf(
                strapSettings(
                    viewModel = viewModel,
                    isConnected = link.connected,
                    isSample = isSample,
                    askSettings = { asks = StrapAsks.Settings },
                    askHistoryAck = { asks = StrapAsks.HistoryAck },
                ),
            ),
            related = listOf(related(reads, isSample, actions)),
            last = {
                if (isSample) {
                    Off("Forget strap")
                } else {
                    Column {
                        GooseButton("Forget strap", GooseButtonKind.Destructive, Modifier.testTag("strap.forget")) { asks = StrapAsks.Forget }
                        if (notForgotten) {
                            GooseProblemLine("Not forgotten. The strap is still paired.", retry = GooseAction("Try again") { forget() })
                        }
                    }
                }
            },
        )
    }
    if (showsMotion && !isSample) MotionRoute(viewModel.ble) { showsMotion = false }
    if (confirmClearSyncHold && !isSample) {
        val tokens = GooseTheme.tokens
        AlertDialog(
            onDismissRequest = { confirmClearSyncHold = false },
            containerColor = tokens.sheet,
            titleContentColor = tokens.textPrimary,
            textContentColor = tokens.textSecondary,
            title = { GooseText("Clear stuck sync hold?", GooseType.CardTitle) },
            text = {
                GooseText(
                    "This clears the saved sync hold so Goose can resume draining your strap from its current position. All stored sleep, HRV, recovery, and dose data stay untouched.",
                    GooseType.Body,
                    color = tokens.textSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearSyncHold = false
                        if (!clearingSyncHold) {
                            clearingSyncHold = true
                            scope.launch {
                                try {
                                    viewModel.clearStuckSyncHold()
                                } finally {
                                    clearingSyncHold = false
                                }
                            }
                        }
                    },
                    modifier = Modifier.testTag(STRAP_CLEAR_STUCK_HOLD_CONFIRM_TAG),
                    enabled = !clearingSyncHold,
                ) {
                    GooseText("Clear hold", GooseType.Choice, color = tokens.low)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmClearSyncHold = false },
                    modifier = Modifier.testTag(STRAP_CLEAR_STUCK_HOLD_CANCEL_TAG),
                ) {
                    GooseText("Cancel", GooseType.Choice, color = tokens.textSecondary)
                }
            },
        )
    }
}

// The charge

/** How long the charge lasts while the strap is there, and when it was read while it is not. */
private fun beside(
    battery: StrapBattery, isLive: Boolean, isCharging: Boolean, zone: ZoneId, today: LocalDate,
): GooseSupporting? {
    if (isLive) {
        val estimate = battery.estimate?.takeUnless { isCharging } ?: return null
        return GooseSupporting.Reading(
            label = "Lasts about", shown = GooseShown.Value(GooseFormatter.batteryLasts(estimate.remainingHours)),
            line = GooseFormatter.batteryRate(isMeasured = estimate.measured),
        )
    }
    return GooseSupporting.Reading(
        label = "Read at", shown = GooseShown.Value(GooseReadout(listOf(GooseReadoutPart(GooseFormatter.time(battery.readAt, zone))))),
        line = GooseFormatter.shortDate(Instant.ofEpochSecond(battery.readAt).atZone(zone).toLocalDate(), today),
    )
}

@Composable
private fun BatteryPlot(battery: StrapBattery, zone: ZoneId, today: LocalDate) {
    val line = battery.line
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        edgeToEdge {
            GooseDayLine(
                lines = listOf(line.series), unit = GooseFormatter.batteryUnit, start = line.start, end = line.end, zone = zone,
                guide = { GooseFormatter.percent(it).parts.firstOrNull()?.number ?: GooseFormatter.noValue },
                read = { moment -> line.value(moment)?.let { listOf("" to GooseShown.Value(GooseFormatter.percent(it))) }.orEmpty() },
                emptyReason = GooseMissing.NotKnown, scale = 0.0..100.0, longestSilence = line.longestSilence, now = line.now,
                height = GooseDayLineHeight.Large,
            )
        }
        battery.charged?.let { GooseText(GooseFormatter.batteryCharged(it.at, it.from, zone, today), GooseType.Detail) }
    }
}

// Sync

private fun syncSection(
    viewModel: AppViewModel, link: StrapLinkFacts, reads: StrapReads?, lastSync: Long?, isSyncRead: Boolean, isWorking: Boolean, isSample: Boolean,
    now: Long, zone: ZoneId, today: LocalDate,
    clearingSyncHold: Boolean = false,
    onRequestClearHold: (() -> Unit)? = null,
): GooseSection {
    val isSyncing = !isSample && link.connected && isWorking
    // Reading what the strap holds changes nothing on it.
    val ask = if (!isSample && link.connected && !isSyncing) GooseAction("Sync now") { viewModel.syncNow() } else null
    return GooseSection(
        title = if (isSyncing) "Syncing" else "Sync", action = ask, icon = GooseIcon.Again.takeIf { ask != null },
        note = if (isSample) null else ({ SyncLines(viewModel, link, reads?.damaged.orEmpty().map { it.line(GooseFormatter.dateTime(it.atMs / 1_000, zone, today = today)) }) }),
        below = if (!isSample && link.hasPersistedSyncHold && onRequestClearHold != null) ({
            GooseButton(
                label = "Clear stuck sync hold",
                kind = GooseButtonKind.Secondary,
                modifier = Modifier.testTag(STRAP_CLEAR_STUCK_HOLD_BUTTON_TAG),
                enabled = !isSyncing && !clearingSyncHold,
                working = clearingSyncHold,
                press = onRequestClearHold,
            )
        }) else null,
    ) {
        // Only one that came to its end counts, so there is none while the strap is not told what is saved.
        val at = if (isSample) LocalGooseStrapNow.current?.syncedAt else lastSync
        if (at != null && at > 0) {
            GooseListRow(
                title = "Last full sync", kind = GooseRowKind.Fact(GooseFormatter.ago(at, now = now)),
                detail = GooseFormatter.dateTime(at, zone, today = today),
            )
        } else {
            GooseListRow(title = "Last full sync", kind = GooseRowKind.Fact(if (isSyncRead || isSample) "None" else GooseMissing.NotKnown.text))
        }
        if (isSample) {
            NotInSample("Sync now")
        } else {
            reads?.waits(link.newestOnStrap.takeIf { link.isBehind })?.let { waits ->
                GooseListRow(
                    title = "Still on the strap", kind = GooseRowKind.Fact(readout = GooseFormatter.duration((waits.last - waits.first) / 60.0)),
                    detail = GooseFormatter.since(waits.first, zone, today),
                )
            }
        }
    }
}

/** What held the last sync back, what became of old records, and what the strap keeps to itself. */
@Composable
private fun SyncLines(viewModel: AppViewModel, link: StrapLinkFacts, damaged: List<String>) {
    val rawGoesOn by viewModel.ble.imuSession.unasked.goesOn.collectAsStateWithLifecycle()
    val ackEnabled = rememberStrapMemoryChoice() == StrapMemoryChoice.ON && NoopPrefs.historyAckOffered
    val syncHoldLine = when {
        link.newestOnStrap != null && !link.isBehind -> null
        !NoopPrefs.historyAckOffered -> GooseFormatter.tellStrapNotOffered()
        !ackEnabled -> GooseFormatter.tellStrapNow(on = false)
        else -> null
    }
    val lines = listOfNotNull(
        link.syncProblem,
        link.historyNote,
        GooseFormatter.rawRecordingGoesOn().takeIf { rawGoesOn },
        syncHoldLine,
    ) + damaged
    Column(Modifier.testTag("strap.syncLines"), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        for (line in lines) GooseText(line, GooseType.Detail)
    }
}

// This strap

private fun thisStrap(
    viewModel: AppViewModel, link: StrapLinkFacts, reads: StrapReads?, clock: WhoopBleClient.ClockQuestion?, isSample: Boolean,
    now: Long, zone: ZoneId, today: LocalDate, resumes: Int, actions: StrapPageActions, connect: () -> Unit, askClock: () -> Unit, openMotion: () -> Unit,
) = GooseSection(
    title = "This strap",
    below = { if (isSample) Off("Connect strap") else LinkButton(viewModel, link, resumes, connect) },
) {
    if (isSample) {
        NotInSample("Wrist alerts")
        NotInSample("ECG recordings")
        NotInSample("Motion recordings")
    } else {
        actions.openWristAlerts?.let { open ->
            WristAlerts(resumes, open)
            StrapAlarmRow(viewModel, open)
        }
        GooseListRow(
            title = "ECG recordings", modifier = Modifier.testTag("strap.ecg"), open = actions.openEcg,
            kind = GooseRowKind.Link(reads?.ecg?.let { if (it == 0) "None" else GooseFormatter.count(it) }),
        )
        GooseListRow(
            title = "Motion recordings", kind = GooseRowKind.Link("Recorded readings"), modifier = Modifier.testTag("strap.motion"), open = openMotion,
        )
    }
    GooseListRow(
        title = "Model",
        kind = when {
            reads == null -> GooseRowKind.Reading(GooseShown.Loading)
            reads.device == null -> GooseRowKind.Fact(GooseMissing.NotKnown.text)
            else -> GooseRowKind.Fact(modelOf(reads.device))
        },
    )
    if (isSample) {
        NotInSample("Firmware")
        NotInSample("Clock")
        NotInSample("Connection")
    } else {
        val firmware = link.firmware.takeIf { link.connected } ?: reads?.lastLink?.firmwareVersion
        if (firmware.isNullOrBlank()) {
            GooseListRow(
                title = "Firmware", kind = GooseRowKind.Fact(GooseMissing.NotKnown.text), detail = "Known once the strap is connected".takeUnless { link.connected },
            )
        } else {
            GooseListRow(title = "Firmware", kind = GooseRowKind.Fact(firmware))
        }
        if (link.connected) {
            ClockRow(reads, clock, zone, today, askClock)
            GooseListRow(title = "Connection", kind = GooseRowKind.Fact(if (link.isSecure) "Secure" else "Not confirmed"))
        }
    }
}

/** `WHOOP 4.0`, also where only the number is stored. */
internal fun modelOf(device: PairedDeviceRow): String =
    if (device.model.contains(device.brand, ignoreCase = true)) device.model else "${device.brand} ${device.model}"

@Composable
private fun WristAlerts(resumes: Int, open: () -> Unit) {
    val context = LocalContext.current
    val status = remember(resumes) { wristAlertStatus(context) }
    GooseListRow(title = "Wrist alerts", kind = GooseRowKind.Link(status), modifier = Modifier.testTag("strap.wristAlerts"), open = open)
}

/** What the core says of the alarm on the strap. It is turned on, and its questions are answered, on Wrist alerts. */
@Composable
private fun StrapAlarmRow(viewModel: AppViewModel, open: () -> Unit) {
    val alarm = rememberStrapAlarm(viewModel)
    if (!alarm.isOff) {
        GooseListRow(
            title = "Wake alarm", kind = GooseRowKind.Link(alarm.value), detail = alarm.text.line, modifier = Modifier.testTag("strap.alarm"), open = open,
        )
    }
}

@Composable
private fun ClockRow(reads: StrapReads?, question: WhoopBleClient.ClockQuestion?, zone: ZoneId, today: LocalDate, ask: () -> Unit) {
    val context = LocalContext.current
    val link = reads?.lastLink
    val set = remember(reads, question) { lastStrapClockSet(context, reads?.device?.peripheralId) }
    val detail = set?.let { GooseFormatter.clockSet(it.atSec, it.differenceSec, zone, today) }
    // Once the user said to leave it nothing asks any more, and the answer can still be changed here.
    if (question?.leftSo == true) {
        GooseListRow(title = "Clock", kind = GooseRowKind.Link("Not in step"), detail = detail, open = ask)
    } else {
        GooseListRow(title = "Clock", kind = GooseRowKind.Fact(clockWords(question != null, set, link)), detail = detail)
    }
}

/** The strap's clock is set only as far as an hour without a question. Further off, its history comes first. */
private const val ASKS_FIRST_MS = 3_600_000L

internal fun clockWords(asks: Boolean, set: StrapClockSet?, link: LinkLedgerRecord?): String {
    val off = link?.let { if (it.clockStatus == null || it.clockStatus == ClockOffsetReason.VALID) it.clockOffsetMs else null }
    return when {
        asks -> "Not in step"
        set != null && link != null && set.atSec * 1_000 >= link.startedAtMs -> if (set.isConfirmed) IN_STEP else "New time not confirmed"
        off == null -> GooseMissing.NotKnown.text
        abs(off) > ASKS_FIRST_MS -> "Set after the history"
        else -> IN_STEP
    }
}

private const val IN_STEP = "In step with this phone"

@Composable
private fun LinkButton(viewModel: AppViewModel, link: StrapLinkFacts, resumes: Int, connect: () -> Unit) {
    val context = LocalContext.current
    val holdsOn by WhoopConnectionService.serviceActive.collectAsStateWithLifecycle()
    val wasStopped = remember(link, holdsOn, resumes) { StrapResume.ownerStopped(context) }
    val stop = @Composable { label: String ->
        GooseButton(label, GooseButtonKind.Secondary, Modifier.testTag("strap.disconnect")) { viewModel.disconnect() }
    }
    if (link.connected) {
        stop("Disconnect strap")
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        if (wasStopped) GooseText("Disconnected by you. Goose does not look for it until you connect.", GooseType.Body)
        GooseButton("Connect strap", GooseButtonKind.Secondary, Modifier.testTag("strap.connect"), press = connect)
        // Goose still looks for it, or keeps itself awake for it.
        if (!wasStopped && GooseLogic.canDisconnectStrap(link.connected, link.scanning, link.bonded, holdsOn)) stop("Stop looking for it")
    }
}

// Settings and related

/** Turning the first off works at once, also while the strap is away. */
private fun strapSettings(
    viewModel: AppViewModel,
    isConnected: Boolean,
    isSample: Boolean,
    askSettings: () -> Unit,
    askHistoryAck: () -> Unit,
) = GooseSection("Strap settings") {
    if (isSample) {
        if (NoopPrefs.historyAckOffered) NotInSample(GooseFormatter.tellStrap())
        NotInSample("Change strap settings")
        NotInSample("Notice the strap when it is near")
    } else {
        if (NoopPrefs.historyAckOffered) TellStrapSettingRow(askTurnOn = askHistoryAck)
        ChangeSettings(isConnected, askSettings)
        NoticeStrap(viewModel)
        if (SamsungBackgroundSettings.visible()) {
            val context = LocalContext.current
            GooseListRow(title = "Never sleeping apps", kind = GooseRowKind.Link(), detail = "This phone may stop Goose in the background") {
                SamsungBackgroundSettings.open(context)
            }
        }
    }
}

/** The one stored strap-memory choice, read again whenever it changes on any screen; fenced off in Sample mode. */
@Composable
internal fun rememberStrapMemoryChoice(): StrapMemoryChoice {
    val context = LocalContext.current
    if (inSample() || NoopPrefs.isSampleContext(context)) return StrapMemoryChoice.OFF
    var choice by remember(context) { mutableStateOf(NoopPrefs.strapMemoryChoice(context)) }
    DisposableEffect(context) {
        val prefs = NoopPrefs.of(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            choice = NoopPrefs.strapMemoryChoice(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        choice = NoopPrefs.strapMemoryChoice(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return choice
}

/** Unanswered opt-in prompt card shown during strap setup/pairing and on Strap Hub (default No / Leave off). */
@Composable
internal fun StrapMemoryPromptCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val sample = inSample() || NoopPrefs.isSampleContext(context)
    fun choose(on: Boolean) = GooseAction(GooseFormatter.tellStrapButton(on)) {
        if (!sample) NoopPrefs.setHistoryAckEnabled(context, on)
    }
    GooseCard(
        title = GooseFormatter.tellStrapQuestion(),
        lines = listOf(GooseFormatter.tellStrapCost(on = true), GooseFormatter.tellStrapCost(on = false)),
        buttons = listOf(
            GooseSheetButton(choose(on = true), GooseButtonKind.Destructive),
            GooseSheetButton(choose(on = false), GooseButtonKind.Main),
        ),
        modifier = modifier.testTag(STRAP_MEMORY_CARD_TAG),
    )
}

/** Actionable Strap settings toggle row showing current state and allowing immediate opt-out or confirmed opt-in. */
@Composable
internal fun TellStrapSettingRow(askTurnOn: () -> Unit) {
    val context = LocalContext.current
    if (inSample() || NoopPrefs.isSampleContext(context)) {
        NotInSample(GooseFormatter.tellStrap())
        return
    }
    val isOn = rememberStrapMemoryChoice() == StrapMemoryChoice.ON && NoopPrefs.historyAckOffered
    GooseListRow(
        title = GooseFormatter.tellStrap(),
        detail = GooseFormatter.tellStrapNow(on = isOn),
        modifier = Modifier.testTag(STRAP_HISTORY_ACK_ROW_TAG),
        kind = GooseRowKind.Toggle(isOn) { on ->
            if (on) askTurnOn() else NoopPrefs.setHistoryAckEnabled(context, false)
        },
    )
}

@Composable
private fun ChangeSettings(isConnected: Boolean, ask: () -> Unit) {
    val context = LocalContext.current
    val isOn = rememberStrapSettingWrites()
    if (isConnected || isOn) {
        GooseListRow(
            title = "Change strap settings", detail = "Lets Goose write its name and options", modifier = Modifier.testTag("strap.settings"),
            kind = GooseRowKind.Toggle(isOn) { on -> if (on) ask() else NoopPrefs.setStrapSettingWritesEnabled(context, false) },
        )
    } else {
        GooseListRow(title = "Change strap settings", kind = GooseRowKind.NotYet("Needs the strap connected"))
    }
}

/** The one stored choice, read again whenever it changes, on whichever page that happened. */
@Composable
private fun rememberStrapSettingWrites(): Boolean {
    val context = LocalContext.current
    var isOn by remember(context) { mutableStateOf(NoopPrefs.strapSettingWritesEnabled(context)) }
    DisposableEffect(context) {
        val prefs = NoopPrefs.of(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> isOn = NoopPrefs.strapSettingWritesEnabled(context) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return isOn
}

/** The phone itself can watch for the strap, and then wakes Goose. */
@Composable
private fun NoticeStrap(viewModel: AppViewModel) {
    val context = LocalContext.current
    val status by viewModel.companionStatus.collectAsStateWithLifecycle()
    val says: StrapCompanionReadout = remember(status) { GooseLogic.strapCompanionReadout(status, hasStrap = viewModel.hasCompanionTarget()) }
    val title = "Notice the strap when it is near"
    if (says.tone == CompanionTone.DIM) {
        GooseListRow(title = title, kind = GooseRowKind.NotYet(says.label))
        return
    }
    GooseListRow(
        title = title, detail = says.label, enabled = says.switchEnabled,
        kind = GooseRowKind.Toggle(says.checked) { on ->
            if (on) context.findComponentActivity()?.let(viewModel::requestCompanionEnable) else viewModel.disableCompanion()
        },
    )
}

private fun related(reads: StrapReads?, isSample: Boolean, actions: StrapPageActions) = GooseSection("Related") {
    if (isSample) {
        NotInSample("Paired devices")
        NotInSample("Data sources")
        NotInSample("Diagnostics")
    } else {
        GooseListRow(
            title = "Paired devices", kind = GooseRowKind.Link(reads?.paired?.let { GooseFormatter.count(it) }), modifier = Modifier.testTag("strap.devices"),
            open = actions.openDevices,
        )
        GooseListRow(title = "Data sources", kind = GooseRowKind.Link(), open = actions.openDataSources)
        actions.openDiagnostics?.let { open -> GooseListRow(title = "Diagnostics", kind = GooseRowKind.Link(), open = open) }
    }
}

// No strap

@Composable
private fun NoStrapPage(
    header: GooseHeader,
    card: (@Composable () -> Unit)?,
    actions: StrapPageActions,
    isBluetoothAllowed: Boolean,
    switches: List<GooseSection> = emptyList(),
) = GooseDetailPage(
    header = header,
    modifier = Modifier.testTag("screen.strapHubAndDevices"),
    card = card ?: {
        GooseCard(
            title = "Pair your strap",
            lines = listOf("Heart rate, sleep, strain and recovery come from your WHOOP strap. Doses work without one."),
            buttons = listOf(
                GooseSheetButton(GooseAction("Import data", run = actions.openDataSources), GooseButtonKind.Secondary),
                GooseSheetButton(GooseAction("Pair strap", run = actions.openDevices), GooseButtonKind.Main),
            ),
            modifier = Modifier.testTag("strap.pair"),
        )
    },
    figure = {},
    stateLine = { GooseText("Put the strap in pairing mode and keep it close. Goose looks for it only after you tap", GooseType.Detail) },
    parts = listOf(
        GooseSection("With a strap") {
            GooseListRow(title = "Battery and sync", kind = GooseRowKind.NotYet(NEEDS_STRAP))
            GooseListRow(title = "ECG and motion recordings", kind = GooseRowKind.NotYet(NEEDS_STRAP))
            GooseListRow(title = "Wrist alerts", kind = GooseRowKind.NotYet(NEEDS_STRAP))
        },
        GooseSection("Without a strap") {
            GooseListRow(title = "Data sources", kind = GooseRowKind.Link(), open = actions.openDataSources)
            // Nothing asks for it here: the phone does, when a strap is looked for.
            GooseListRow(title = "Bluetooth access", kind = GooseRowKind.Fact(if (isBluetoothAllowed) "Allowed" else "Not allowed yet"))
        },
    ),
    switches = switches,
)

private const val NEEDS_STRAP = "Needs a strap"

// The questions

internal fun forgetQuestion(name: String?, forget: () -> Unit, close: () -> Unit) = GooseSheetQuestion(
    title = GooseFormatter.forgetStrapQuestion(name ?: "the strap"),
    sentences = listOf(
        "Goose stops connecting to it. All its days stay on this phone. This cannot be undone, but the strap can be paired again.",
        FORGET_STRAP_ALARM_WARNING,
    ),
    buttons = listOf(
        GooseSheetButton(
            GooseAction("Forget strap") {
                close()
                forget()
            },
            GooseButtonKind.Destructive,
        ),
        GooseSheetButton(GooseAction("Keep strap", run = close), GooseButtonKind.Main),
    ),
)

internal fun historyAckQuestion(answer: (Boolean) -> Unit, close: () -> Unit) = GooseSheetQuestion(
    title = GooseFormatter.tellStrapQuestion(),
    sentences = listOf(
        GooseFormatter.tellStrapCost(on = true),
        GooseFormatter.tellStrapCost(on = false),
    ),
    buttons = listOf(
        GooseSheetButton(
            GooseAction(GooseFormatter.tellStrapButton(on = true)) {
                close()
                answer(true)
            },
            GooseButtonKind.Destructive,
        ),
        GooseSheetButton(
            GooseAction(GooseFormatter.tellStrapButton(on = false)) {
                close()
                answer(false)
            },
            GooseButtonKind.Main,
        ),
    ),
)

private fun settingsQuestion(turnOn: () -> Unit, close: () -> Unit) = GooseSheetQuestion(
    title = "Change strap settings?",
    sentences = listOf(
        "Goose can then write the strap's name and options. They are stored on the strap, and stay there also when this is off again.",
    ),
    buttons = listOf(
        GooseSheetButton(
            GooseAction("Turn on") {
                close()
                turnOn()
            },
            GooseButtonKind.Destructive,
        ),
        GooseSheetButton(GooseAction("Keep off", run = close), GooseButtonKind.Main),
    ),
)

private fun clockQuestionAgain(
    clock: WhoopBleClient.ClockQuestion, now: Long, zone: ZoneId, today: LocalDate, answer: (Boolean) -> Unit, close: () -> Unit,
) = GooseSheetQuestion(
    title = clock.words.title, sentences = clockLines(clock, now, zone, today),
    buttons = listOf(
        GooseSheetButton(
            GooseAction(clock.words.setLabel) {
                close()
                answer(true)
            },
            GooseButtonKind.Secondary,
        ),
        GooseSheetButton(GooseAction(clock.words.keepLabel, run = close), GooseButtonKind.Main),
    ),
)

// Small parts

@Composable
private fun NotInSample(title: String) = GooseListRow(title = title, kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))

/** A button that would reach the real strap. */
@Composable
private fun Off(label: String) = Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
    GooseButton(label, GooseButtonKind.Secondary, enabled = false) {}
    GooseText(NOT_IN_SAMPLE, GooseType.Detail)
}
