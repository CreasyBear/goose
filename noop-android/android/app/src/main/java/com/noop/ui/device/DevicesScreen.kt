package com.noop.ui.device

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.count
import com.noop.biohack.format.forgetStrapQuestion
import com.noop.ble.SourceIdentity
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.core.CoreBackup
import com.noop.core.CoreDeviceData
import com.noop.core.runCatchingCancellable
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.domain.GooseSessionClocks
import com.noop.domain.displayName
import com.noop.domain.isPairedStrap
import com.noop.domain.logicalDayNow
import com.noop.domain.whoopPairedRow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.StrapMemoryChoice
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.motionCleanup
import com.noop.ui.resolveMotionCleanup
import com.noop.testcentre.ImuSessionFileStore
import com.noop.ui.WhoopMergeRunner
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSettingsPage
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.rememberRequestScan
import kotlinx.coroutines.launch

/**
 * Paired devices: a strap is looked for and paired here, and each device of the list can be used, named, forgotten or emptied. The
 * iPhone pairs the first strap that answers, on its Strap page, and has no page like this one yet.
 *
 * Forgetting a device keeps its days. Only the button that says so deletes them.
 */
@Composable
fun GooseDevicesScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenDataSources: () -> Unit,
) {
    val header = GooseHeader(title = "Paired devices", back = GooseAction("Back") {
        viewModel.stopWhoopScan()
        onBack()
    })
    if (inSample()) {
        // Both act on the user's own straps, and the sample person's has none that can be reached.
        GooseSettingsPage(
            header = header, modifier = Modifier.testTag("screen.devices"),
            sections = listOf(
                GooseSection {
                    GooseListRow(title = "Pair a strap", kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))
                    GooseListRow(title = "Your devices", kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))
                },
            ),
        )
        return
    }

    val now = rememberPageClock()
    val context = LocalContext.current
    val zone = GooseSessionClocks.current().zone
    val chrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val state = chrome.state(sample = false)
    val link = rememberStrapLink(viewModel)
    val clock by viewModel.clockQuestion.collectAsStateWithLifecycle()
    val several by viewModel.strapChoice.collectAsStateWithLifecycle()
    val notice by viewModel.pairingNotice.collectAsStateWithLifecycle()
    val devicesChanged by viewModel.devicesChanged.collectAsStateWithLifecycle()
    val connect = rememberRequestScan { viewModel.connect() }
    val strapMemory = rememberStrapMemoryChoice()
    var asksHistoryAck by rememberSaveable { mutableStateOf(false) }

    // Also a strap that was picked or paired here is stored after its rows are gone.
    var devices by remember { mutableStateOf<List<PairedDeviceRow>?>(null) }
    var notRead by remember { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }
    val cleanup = motionCleanupSection(viewModel, devicesChanged, tries) { tries++ }
    LaunchedEffect(devicesChanged, tries) {
        runCatchingCancellable { viewModel.pairedDevices() }.fold({
            devices = it
            notRead = false
        }, { notRead = true })
    }

    val pairing = rememberPairing(viewModel)
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    var asksToCombine by rememberSaveable { mutableStateOf(false) }
    val combining = rememberCombining(viewModel, ask = { asksToCombine = true })
    val activeQuestion = when {
        asksToCombine -> combining.question { asksToCombine = false }
        asksHistoryAck -> historyAckQuestion(
            answer = { if (!NoopPrefs.isSampleContext(context)) NoopPrefs.setHistoryAckEnabled(context, it) },
        ) { asksHistoryAck = false }
        else -> null
    }
    GooseQuestionOver(activeQuestion) {
        val choice = several
        GooseSettingsPage(
            header = header,
            modifier = Modifier.testTag("screen.devices"),
            card = when {
                // Without Bluetooth nothing else can be put right.
                state == GooseStrapState.NotAllowed || state == GooseStrapState.BluetoothOff || (choice == null && strapNeedsUser(state, link, clock)) ->
                    ({ StrapCard(state, link, clock, now, zone, logicalDayNow(), viewModel, connect) })
                choice != null -> ({ SeveralStraps(choice, pick = { viewModel.pickStrap(choice.model, it) }, later = viewModel::dismissStrapChoice) })
                NoopPrefs.historyAckOffered && strapMemory == StrapMemoryChoice.NOT_ASKED && devices.hasStrap() ->
                    ({ StrapMemoryPromptCard() })
                else -> null
            },
            sections = listOfNotNull(
                cleanup,
                pairSection(pairing, devices, notice),
                nearbySection(pairing, devices),
                GooseSection("Strap settings") { TellStrapSettingRow { asksHistoryAck = true } }.takeIf { NoopPrefs.historyAckOffered },
                devicesSection(devices, notRead, state, retry = { tries++ }) { opened = it },
                combining.section(),
                GooseSection("Related") { GooseListRow(title = "Data sources", kind = GooseRowKind.Link(), open = onOpenDataSources) },
            ),
        )
    }
    devices?.firstOrNull { it.id == opened }?.let { device ->
        DeviceSheet(viewModel, device) {
            opened = null
            tries++
        }
    }
}

/** Separate from the device row, which may already have been removed on a previous start. */
@Composable
private fun motionCleanupSection(viewModel: AppViewModel, changes: Int, tries: Int, reload: () -> Unit): GooseSection? {
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<ImuSessionFileStore.Cleanup?>(null) }
    var unreadable by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    LaunchedEffect(changes, tries) {
        val read = runCatchingCancellable { viewModel.motionCleanup() }
        pending = read.getOrNull()
        unreadable = read.isFailure
    }
    if (unreadable) return GooseSection("Device files") {
        GooseProblemLine("Goose could not check the last deletion.", retry = GooseAction("Try again", run = reload))
    }
    val offer = pending ?: return null
    return GooseSection("Device files") {
        GooseProblemLine(
            if (offer.confirmed) "Device data was deleted. Cleanup of queued readings or motion files is unfinished."
            else "Goose could not confirm deletion. Keep the files to resume any waiting readings.",
            retry = GooseAction(if (offer.confirmed) "Finish cleanup" else "Keep device files", enabled = !working) {
                if (!working) {
                    working = true
                    val generation = viewModel.noopApp.writerAdmission.currentGeneration()
                    scope.launch {
                        wentThrough { viewModel.resolveMotionCleanup(offer, generation) }
                        working = false
                        reload()
                    }
                }
            },
        )
    }
}

// Pairing

/** Looking for a strap of one kind. Nothing is looked for until the user says which. */
private class Pairing(
    val model: WhoopModel?,
    val isLooking: Boolean,
    val found: List<WhoopBleClient.DiscoveredWhoop>,
    /** The new strap takes over the entry of the one before, and with it its days. */
    val replaces: Boolean,
    val setReplaces: (Boolean) -> Unit,
    val look: (WhoopModel) -> Unit,
    val pair: (WhoopBleClient.DiscoveredWhoop) -> Unit,
)

@Composable
private fun rememberPairing(viewModel: AppViewModel): Pairing {
    var model by rememberSaveable { mutableStateOf<WhoopModel?>(null) }
    var replaces by rememberSaveable { mutableStateOf(true) }
    val link = rememberStrapLink(viewModel)
    val found by viewModel.discoveredWhoops.collectAsStateWithLifecycle()
    val scan = rememberRequestScan { model?.let { viewModel.presentWhoopScan(it) } }
    DisposableEffect(viewModel) { onDispose { viewModel.stopWhoopScan() } }
    return Pairing(
        model = model, isLooking = model != null && link.scanning, found = if (model == null) emptyList() else found, replaces = replaces,
        setReplaces = { replaces = it },
        look = {
            model = it
            scan()
        },
        pair = { strap ->
            model?.let { kind ->
                viewModel.stopWhoopScan()
                // Without an entry to take over, the core gives the strap its own.
                viewModel.registerWhoopInBackground(whoopPairedRow(strap, kind, GooseSessionClocks.current().nowSec()), replaces = replaces, makeActive = true)
                model = null
            }
        },
    )
}

private fun List<PairedDeviceRow>?.hasStrap(): Boolean = this?.any { SourceIdentity.isWhoop(it) && isPairedStrap(it) } == true

private fun pairSection(pairing: Pairing, devices: List<PairedDeviceRow>?, notice: String?) = GooseSection(
    title = "Pair a strap",
    note = {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            if (notice != null) GooseProblemLine(notice)
            GooseText(
                when (pairing.model) {
                    null -> "Choose the kind of strap you have. Goose then looks for it nearby."
                    WhoopModel.WHOOP4 -> "Double-tap the sensor side until the blue light pulses, and keep the strap close."
                    WhoopModel.WHOOP5_MG -> "Keep the strap awake and close to this phone."
                },
                GooseType.Detail,
            )
        }
    },
) {
    for (model in listOf(WhoopModel.WHOOP5_MG, WhoopModel.WHOOP4)) {
        GooseListRow(
            title = if (model == WhoopModel.WHOOP4) "WHOOP 4.0" else "WHOOP 5.0 or MG", kind = GooseRowKind.Pick(chosen = pairing.model == model),
            modifier = Modifier.testTag("devices.${model.name}"),
        ) { pairing.look(model) }
    }
    if (devices.hasStrap()) {
        GooseListRow(
            title = "It takes the place of my strap", kind = GooseRowKind.Toggle(pairing.replaces, pairing.setReplaces),
            detail = if (pairing.replaces) "The days of both stand together" else "It gets an entry of its own, for a second person",
        )
    }
}

/** What was found, the strongest first. Null until a kind is chosen. */
private fun nearbySection(pairing: Pairing, devices: List<PairedDeviceRow>?): GooseSection? {
    val model = pairing.model ?: return null
    return GooseSection(
        title = if (pairing.isLooking) "Looking for straps" else "Straps nearby",
        action = GooseAction("Look again") { pairing.look(model) }.takeUnless { pairing.isLooking }, icon = GooseIcon.Again.takeUnless { pairing.isLooking },
        note = if (pairing.found.isNotEmpty()) null else ({
            GooseText(if (pairing.isLooking) "None found yet" else "None found. Keep the strap close and look again.", GooseType.Detail)
        }),
    ) {
        for (strap in pairing.found.sortedByDescending { if (it.rssi == 0) Int.MAX_VALUE else it.rssi }) {
            val isMine = devices.orEmpty().any { isPairedStrap(it) && it.peripheralId.equals(strap.address, ignoreCase = true) }
            GooseListRow(
                title = nameOf(strap), detail = howNear(strap),
                // The end of its address tells two of one name apart.
                kind = GooseRowKind.Fact(if (isMine) "Paired" else strap.address.takeLast(5)),
                modifier = Modifier.testTag("devices.found"), action = GooseAction("Pair", spoken = "Pair ${nameOf(strap)}") { pairing.pair(strap) },
            )
        }
    }
}

private fun nameOf(strap: WhoopBleClient.DiscoveredWhoop): String = strap.name?.takeIf { it.isNotBlank() } ?: "WHOOP"

/** One that is connected already may not be heard. It stands in the list with a signal of 0, and that is no signal. */
internal fun howNear(strap: WhoopBleClient.DiscoveredWhoop): String = when {
    strap.rssi == 0 -> "Connected already"
    strap.rssi >= -65 -> "Close"
    strap.rssi >= -80 -> "Near"
    else -> "Far"
}

/** More than one strap answered, and no page was told which is the user's. So nothing has connected yet. */
@Composable
private fun SeveralStraps(asked: WhoopBleClient.StrapQuestion, pick: (WhoopBleClient.DiscoveredWhoop) -> Unit, later: () -> Unit) = GooseCard(
    title = "Which strap is yours?",
    lines = listOf("More than one answered. Goose connects to the one you choose, and the strongest signal is first."),
    rows = {
        for (strap in asked.straps) {
            GooseListRow(title = nameOf(strap), kind = GooseRowKind.Pick(chosen = false), detail = howNear(strap)) { pick(strap) }
        }
    },
    buttons = listOf(GooseSheetButton(GooseAction("Not now", run = later), GooseButtonKind.Secondary)),
    modifier = Modifier.testTag("devices.several"),
)

// The list

private fun devicesSection(
    devices: List<PairedDeviceRow>?, notRead: Boolean, state: GooseStrapState, retry: () -> Unit, open: (String) -> Unit,
) = GooseSection(
    title = "Your devices",
    note = when {
        notRead -> ({ GooseProblemLine("Goose could not read its list of devices.", retry = GooseAction("Try again", run = retry)) })
        devices != null && devices.none(::isListed) -> ({ GooseText("No device paired yet", GooseType.Detail) })
        else -> null
    },
) {
    if (devices == null) {
        GooseListRow(title = "Devices", kind = GooseRowKind.Reading(if (notRead) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading))
    }
    for (device in devices.orEmpty().filter(::isListed)) {
        GooseListRow(
            title = displayName(device), kind = GooseRowKind.Link(statusOf(device)), modifier = Modifier.testTag("devices.device"),
            detail = state.text.takeIf { device.status == DeviceStatus.active.name && isPairedStrap(device) },
        ) { open(device.id) }
    }
}

/** The entry of a new store names no device yet. One that was removed stays in the list, because its days are here. */
private fun isListed(device: PairedDeviceRow): Boolean = isPairedStrap(device) || device.status == DeviceStatus.archived.name || !SourceIdentity.isWhoop(device)

private fun statusOf(device: PairedDeviceRow): String = when (device.status) {
    DeviceStatus.active.name -> "In use"
    DeviceStatus.archived.name -> "Forgotten"
    else -> "Not in use"
}

/** What a sheet about one device asks before it goes on. */
private enum class DeviceAsks { Discard, Forget, Empty, Remove }

/** One device: its name, whether Goose uses it, and what can be taken away. */
@Composable
private fun DeviceSheet(viewModel: AppViewModel, device: PairedDeviceRow, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val offered = remember(device.id) { device }
    val generation = remember(device.id) { viewModel.noopApp.writerAdmission.currentGeneration() }
    val isForgotten = device.status == DeviceStatus.archived.name
    val stored = device.nickname.orEmpty()
    var name by rememberSaveable(device.id) { mutableStateOf(stored) }
    // A recreated sheet has read a new device snapshot. Ask again against that snapshot.
    var asks by remember(device.id) { mutableStateOf<DeviceAsks?>(null) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val hasChange = name.trim() != stored.trim()

    fun act(failed: String, erasing: Boolean = false, write: suspend () -> Unit) {
        if (working) return
        asks = null
        working = true
        problem = null
        scope.launch {
            val done = wentThrough(write)
            if (done || (erasing && runCatchingCancellable { viewModel.motionCleanup() }.getOrNull() != null)) {
                close()
            } else {
                working = false
                problem = failed
            }
        }
    }

    fun button(label: String, kind: GooseButtonKind, run: () -> Unit) = GooseSheetButton(GooseAction(label, run = run), kind)
    val shown = displayName(device)
    val question = when (asks) {
        null -> null
        DeviceAsks.Discard -> GooseSheetQuestion(
            title = "Discard this change?", sentences = listOf("The device keeps the name it has."),
            buttons = listOf(button("Discard change", GooseButtonKind.Destructive, close), button("Keep editing", GooseButtonKind.Main) { asks = null }),
        )
        DeviceAsks.Forget -> GooseSheetQuestion(
            title = GooseFormatter.forgetStrapQuestion(shown),
            sentences = listOfNotNull(
                "Goose stops connecting to it. All its days stay on this phone, and it can be used again from the list.",
                FORGET_STRAP_ALARM_WARNING.takeIf { SourceIdentity.isWhoop(device) },
            ),
            buttons = listOf(
                button("Forget device", GooseButtonKind.Destructive) {
                    act("Not forgotten. The device is still paired.") { viewModel.archivePairedDevice(device.id) }
                },
                button("Keep device", GooseButtonKind.Main) { asks = null },
            ),
        )
        DeviceAsks.Empty -> GooseSheetQuestion(
            title = "Delete this device’s data?",
            sentences = listOf("Its readings, nights, workouts and Test Centre motion files go. The device stays paired. This cannot be undone.",
                "Recordings saved in Motion stay on this phone."),
            buttons = listOf(
                button("Delete its data", GooseButtonKind.Destructive) {
                    act("Deletion was not confirmed. Check the device and stop any recording first.", erasing = true) {
                        viewModel.deletePairedDeviceData(device.id, generation, offered)
                    }
                },
                button("Keep its data", GooseButtonKind.Main) { asks = null },
            ),
        )
        DeviceAsks.Remove -> GooseSheetQuestion(
            title = "Delete this device and its data?",
            sentences = listOf("Its readings, nights, workouts and Test Centre motion files go, and it leaves the list. This cannot be undone.",
                "Recordings saved in Motion stay on this phone."),
            buttons = listOf(
                button("Delete device and data", GooseButtonKind.Destructive) {
                    act("Deletion was not confirmed. Check the device and stop any recording first.", erasing = true) {
                        viewModel.forgetPairedDevice(offered, generation)
                    }
                },
                button("Keep it", GooseButtonKind.Main) { asks = null },
            ),
        )
    }
    val use = if (device.status == DeviceStatus.active.name) null else button("Use this device", GooseButtonKind.Secondary) {
        act("Not changed. Goose still uses the device it used before.") { check(viewModel.setActiveDevice(device.id)) { "The device was not switched" } }
    }
    GooseSheet(
        title = shown,
        dismiss = { if (hasChange) asks = DeviceAsks.Discard else close() },
        footer = {
            GooseSheetFooter(
                lines = emptyList(),
                buttons = listOfNotNull(
                    use,
                    GooseSheetButton(
                        GooseAction("Save name", enabled = hasChange) {
                            act("Not saved. The phone could not write it.") { viewModel.renamePairedDevice(device.id, name.trim().ifEmpty { null }) }
                        },
                        GooseButtonKind.Main,
                    ),
                ),
                problem = problem,
                working = working,
            )
        },
        question = question,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S40)) {
            GooseField(label = "Name", text = name, change = { name = it }, placeholder = modelOf(device), id = "device.name")
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                if (!isForgotten) GooseButton("Forget device", GooseButtonKind.Destructive, enabled = !working) { asks = DeviceAsks.Forget }
                if (isForgotten) {
                    GooseButton("Delete device and data", GooseButtonKind.Destructive, enabled = !working) { asks = DeviceAsks.Remove }
                } else {
                    GooseButton("Delete its data", GooseButtonKind.Destructive, enabled = !working) { asks = DeviceAsks.Empty }
                }
            }
        }
    }
}

// Two entries for one WHOOP

/** Older versions could make a second entry for a strap. The core says when there is one, and joins them after a backup. */
private class Combining(
    private val offer: CoreDeviceData.MergeOffer?,
    private val state: WhoopMergeRunner.State,
    private val ask: () -> Unit,
    private val start: () -> Unit,
) {
    fun section(): GooseSection? {
        if (offer?.needed != true && state is WhoopMergeRunner.State.Idle) return null
        val failed = state as? WhoopMergeRunner.State.Failed
        return GooseSection(
            title = "Two entries for one WHOOP",
            note = if (failed == null) null else ({
                GooseProblemLine(
                    if (failed.why == WhoopMergeRunner.Failure.BACKUP) "Not combined. The backup could not be written."
                    else "Not all of it is combined. What was moved stays where it is now.",
                    retry = GooseAction("Try again", run = ask),
                )
            }),
            below = if (state is WhoopMergeRunner.State.Idle) ({ GooseButton("Combine entries", GooseButtonKind.Secondary, press = ask) }) else null,
        ) {
            if (state is WhoopMergeRunner.State.Working) {
                GooseListRow(title = "Combining", kind = GooseRowKind.Fact(GooseFormatter.count(state.moved)), detail = "Readings moved so far")
            } else {
                GooseListRow(title = offer?.keeperName ?: "WHOOP", kind = GooseRowKind.Fact("Stays"), detail = "The days of the other entry go here")
            }
        }
    }

    fun question(close: () -> Unit) = GooseSheetQuestion(
        title = "Combine the two entries?",
        sentences = listOf("Goose first writes a backup, where you say. Without it nothing is changed. Combining cannot be undone."),
        buttons = listOf(
            GooseSheetButton(
                GooseAction("Back up and combine") {
                    close()
                    start()
                },
                GooseButtonKind.Destructive,
            ),
            GooseSheetButton(GooseAction("Keep both", run = close), GooseButtonKind.Main),
        ),
    )
}

@Composable
private fun rememberCombining(viewModel: AppViewModel, ask: () -> Unit): Combining {
    val context = LocalContext.current
    val state by viewModel.whoopMerge.collectAsStateWithLifecycle()
    val isWorking = state is WhoopMergeRunner.State.Working
    val devicesChanged by viewModel.devicesChanged.collectAsStateWithLifecycle()
    val offer by produceState<CoreDeviceData.MergeOffer?>(null, isWorking, devicesChanged) {
        if (!isWorking) value = runCatchingCancellable { viewModel.whoopMergeOffer() }.getOrNull()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) {
            viewModel.startWhoopMerge(object : WhoopMergeRunner.Backup {
                // Without the doses it is enough: the merge does not touch the journal.
                override fun write(name: String): String? = if (CoreBackup.export(context, uri).isWritten) name else null
            })
        }
    }
    return Combining(offer, state, ask) { picker.launch(viewModel.whoopMergeBackupName()) }
}
