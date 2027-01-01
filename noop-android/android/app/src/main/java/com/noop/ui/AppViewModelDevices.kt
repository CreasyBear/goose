package com.noop.ui

import com.noop.ble.deletingLiveReadings
import com.noop.core.LiveWaiting
import com.noop.ProcessWriterAdmission
import com.noop.allowsExternalLiveAccess
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.testcentre.ImuSessionFileStore
import android.app.Activity
import android.content.Context
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewModelScope
import com.noop.ble.WhoopModel
import com.noop.ble.companion.AndroidCompanionDeviceBackend
import com.noop.ble.companion.CompanionBackends
import com.noop.ble.companion.CompanionEnableStep
import com.noop.ble.WhoopBleClient
import com.noop.core.runCatchingCancellable
import com.noop.domain.LiveConsoleReadout
import com.noop.domain.displayName
import com.noop.domain.isPairedStrap
import com.noop.domain.whoopPairedRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.prefs.NoopPrefs

// MARK: - Devices screen (multi-source Phase 1B)
//
// The Devices screen is a thin UI over the process-wide [DeviceRegistry]. Every mutation goes
// through a registry op here, and (for setActive) the [SourceCoordinator] is told the active device
// changed so it can swap the live BLE source — mirroring the macOS DevicesView, which observes the
// registry's @Published active id directly. The registry's reads are one-shot suspend (not a Flow),

/**
 * Which strap family the picker should sit on, given the two things the app remembers.
 *
 * [recorded] is what service discovery actually saw on the link — `WhoopBleClient.persistSelectedModel`
 * writes it for BOTH the WHOOP4 and the WHOOP5 branch at the moment that family's service is found, so
 * it is positive per-link evidence and it wins. [remembered] is the family half of the saved
 * last-device pair, which only ever stores whatever the picker happened to hold when a strap last
 * bonded; it is a fallback for installs that predate [recorded], not a source of truth, because reading
 * it back into the picker lets a wrong value re-store itself on every restart.
 *
 * The same precedence, for the same reason, is already reasoned out in `AndroidDiagnostics.reportedModel`,
 * which picks `detected ?: remembered` so a report cannot invent a model. Note that `NoopPrefs.lastDevice`
 * widens a MISSING family to WHOOP4 before it ever reaches [remembered], so a null here means "no strap
 * remembered at all", never "remembered without a family" — this function cannot recover the difference
 * and does not try, because both land on WHOOP4 anyway.
 *
 * WHOOP4 remains the last resort so a fresh install behaves as it always has.
 *
 * Pure on purpose: both inputs are read from SharedPreferences at the call sites, and there is no
 * Robolectric in this module, so the decision itself is only testable once it is separated from the
 * `Context` that supplies it.
 */
internal fun resolveSelectedModel(recorded: WhoopModel?, remembered: WhoopModel?): WhoopModel =
    recorded ?: remembered ?: WhoopModel.WHOOP4

/** Make [id] the single active device, then tell the [SourceCoordinator] so it swaps the live source
 *  (a no-op for a single-WHOOP install). False: nothing changed, and the device before is still the active one. Mirrors macOS DevicesView's `registry.setActive`. */
internal suspend fun AppViewModel.setActiveDeviceImpl(id: String): Boolean {
    // Serialize registry setActive + coordinator reconcile + persisted startup identity update
    // under one shared mutation boundary so an in-flight warm read can never reconcile stale A over B (W6.2 N2).
    if (!noopApp.setActiveDeviceAuthoritative(id)) return false
    _pairingNotice.value = null
    withContext(Dispatchers.IO) {
        com.noop.core.CoreShadowHost.followDevices(appContext, id)
    }
    refreshActiveDeviceName()
    return true
}

/** Pairing outlives the page that started it: the page closes as soon as the strap is picked. */
internal fun AppViewModel.registerDeviceInBackgroundImpl(device: com.noop.data.PairedDeviceRow, makeActive: Boolean) {
    pairing(device) { registerDevice(device, makeActive) }
}

private const val NOT_SAVED = "The strap could not be saved, so it is not paired. Pair it again."
private const val NOT_ACTIVE = "The strap is paired, but Goose does not use it yet. Choose it in the list below, and then Use this device."
private const val IS_ACTIVE = "The strap is paired and is the active one. If it does not connect, close Goose and open it again."
private const val NOT_KNOWN = "Goose cannot read its list of devices, so it does not know whether the strap is paired. " +
    "Look for it in the list below before you pair it again."

/**
 * What the devices page says when pairing a strap broke off. Which step failed says nothing about what an earlier step stored,
 * so it goes by [stored]: the list of devices as it is now, or null when it cannot be read.
 */
internal fun pairingWords(id: String, address: String?, stored: List<com.noop.data.PairedDeviceRow>?): String {
    if (stored == null) return NOT_KNOWN
    val entry = stored.filter { it.status != com.noop.data.DeviceStatus.archived.name }.firstOrNull {
        // By its address when it has one: a strap that takes over the one WHOOP entry has another id there.
        if (address.isNullOrBlank()) it.id == id else it.peripheralId.equals(address, ignoreCase = true)
    }
    return when (entry?.status) {
        null -> NOT_SAVED
        com.noop.data.DeviceStatus.active.name -> IS_ACTIVE
        else -> NOT_ACTIVE
    }
}

/** Asks the list of devices what became of a strap whose pairing broke off, and says it on the devices page. */
private suspend fun AppViewModel.sayWhatIsStored(id: String, address: String?) {
    val words = pairingWords(id, address, runCatchingCancellable { noopApp.deviceRegistry.all() }.getOrNull())
    _pairingNotice.value = words
    // What was stored before it broke off belongs in the list on the page.
    if (words != NOT_SAVED) refreshActiveDeviceName()
}

/** Runs [pair], and says on the devices page what is stored when it breaks off. Nobody waits for the answer any more. */
private fun AppViewModel.pairing(device: com.noop.data.PairedDeviceRow, pair: suspend () -> Unit) {
    _pairingNotice.value = null
    viewModelScope.launch {
        runCatchingCancellable { pair() }.onFailure {
            ble.externalLog("Devices: pairing the strap broke off, ${it.javaClass.simpleName}")
            sayWhatIsStored(device.id, device.peripheralId)
        }
    }
}

/** What became of a strap that was to take over the one WHOOP entry. */
internal enum class WhoopTakeOver { DONE, NO_ENTRY, FAILED }

/**
 * One WHOOP entry (fork): pair a WHOOP from the Forge page or the classic wizard. [replaces] true asks
 * the core to let this strap take over the one WHOOP entry; it says so when there is none to
 * take over (a forgotten entry), and then the strap gets its own row, as a second person's strap
 * always does. A core that could not do it is no such answer: the strap is not paired then, because the
 * user did not ask for a second entry. Outlives the page, like [registerDeviceInBackground].
 */
internal fun AppViewModel.registerWhoopInBackgroundImpl(device: com.noop.data.PairedDeviceRow, replaces: Boolean,
                              makeActive: Boolean) {
    pairing(device) {
        val outcome = if (!replaces) WhoopTakeOver.NO_ENTRY else takeOverWhoopEntry(
            peripheralId = device.peripheralId ?: "", model = device.model,
            nickname = device.nickname, makeActive = makeActive,
        )
        when (outcome) {
            WhoopTakeOver.DONE -> ble.externalLog("One WHOOP: the paired strap now backs the WHOOP entry")
            WhoopTakeOver.NO_ENTRY -> registerDevice(device, makeActive)
            WhoopTakeOver.FAILED -> error("the core did not take the strap over")
        }
    }
}

/** Re-read the active device row and republish its display name. Called at launch + after a setActive. */
internal fun AppViewModel.refreshActiveDeviceNameImpl() {
    _devicesChanged.update { it + 1 }
    viewModelScope.launch {
        val all = readDevicesForName() ?: return@launch
        _hasPairedStrap.value = all.any(::isPairedStrap)
        val active = all.firstOrNull { it.status == com.noop.data.DeviceStatus.active.name }
        _activeDeviceName.value = active?.let { displayName(it) }
        // Same read, same row: the name and the "is it a WHOOP" verdict cannot disagree (#2075).
        _activeIsWhoop.value = LiveConsoleReadout.activeIsWhoop(all, active?.id)
        _activeWhoopPeripheralId.value = active
            ?.takeIf { com.noop.ble.SourceIdentity.isWhoop(it) }
            ?.peripheralId
            ?.takeIf { it.isNotBlank() }
        noopApp.companion.strapInUseChanged()
    }
}

/**
 * The list of devices, asked again while it cannot be read. Until it can, nobody knows whose address is shown, and the last
 * strap's clock must not stand under another strap's name.
 */
private suspend fun AppViewModel.readDevicesForName(): List<com.noop.data.PairedDeviceRow>? {
    repeat(DEVICE_LIST_TRIES) { attempt ->
        val read = runCatchingCancellable { noopApp.deviceRegistry.all() }
        read.getOrNull()?.let { return it }
        if (attempt == 0) {
            _activeWhoopPeripheralId.value = null
            ble.externalLog("Devices: the list could not be read (${read.exceptionOrNull()?.javaClass?.simpleName}); trying again")
        }
        kotlinx.coroutines.delay(DEVICE_LIST_AGAIN_MS)
    }
    return null
}

private const val DEVICE_LIST_TRIES = 30
private const val DEVICE_LIST_AGAIN_MS = 2_000L

/** Archive an active or paired device without deleting its recordings. */
internal suspend fun AppViewModel.archivePairedDeviceImpl(id: String) {
    noopApp.retireDevice(id) { noopApp.deviceRegistry.archive(id) }
    refreshActiveDeviceName()
}

internal enum class DeviceErasure { Complete, MotionPending }

/** Both registry methods require a well-formed successful reply. A thrown call, including a
 * lost reply, leaves an unconfirmed plan. No cleanup retry calls the registry. */
internal suspend fun eraseRecordings(
    files: ImuSessionFileStore,
    ids: Set<String>,
    queues: LiveWaiting.Erasure = LiveWaiting.Erasure(),
    eraseRegistry: suspend () -> Unit,
): DeviceErasure {
    currentCoroutineContext().ensureActive()
    val plan = files.prepareErasure(ids, queues.drops)
    currentCoroutineContext().ensureActive()
    return withContext(NonCancellable) {
        eraseRegistry()
        queues.registrySucceeded()
        if (plan == null) return@withContext DeviceErasure.Complete
        // Reporting a file failure as a registry refusal would also make retireDevice try to
        // reconnect a device the core has already removed.
        runCatchingCancellable {
            files.resolveErasure(files.confirmErasure(plan))
            DeviceErasure.Complete
        }.getOrDefault(DeviceErasure.MotionPending)
    }
}

internal fun matchesErasureOffer(id: String, offered: PairedDeviceRow?, actual: PairedDeviceRow?, remove: Boolean): Boolean {
    // Apple Health is an import namespace and need not have a pairing.
    if (offered == null) return !remove && id == com.noop.data.WhoopRepository.APPLE_HEALTH_SOURCE
    return actual != null && offered.id == id && actual.id == id && offered.addedAt == actual.addedAt &&
        offered.peripheralId == actual.peripheralId && offered.sourceKind == actual.sourceKind &&
        offered.status == actual.status && remove == (actual.status == DeviceStatus.archived.name)
}

private suspend fun <T> AppViewModel.deviceWriter(generation: Long, work: suspend () -> T): T {
    val result = noopApp.writerAdmission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, generation) {
        check(allowsExternalLiveAccess(noopApp))
        work()
    }
    check(result is ProcessWriterAdmission.AdmissionResult.Executed)
    return result.value
}

internal suspend fun AppViewModel.eraseDevice(
    id: String, generation: Long, offered: PairedDeviceRow?, removePairing: Boolean,
): DeviceErasure = withContext(Dispatchers.IO) {
    val caller = currentCoroutineContext()
    val files = ImuSessionFileStore(noopApp)
    suspend fun identities(): Set<String> {
        caller.ensureActive()
        check(noopApp.writerAdmission.isGenerationCurrent(generation) && allowsExternalLiveAccess(noopApp))
        val row = deviceRegistry.all().singleOrNull { it.id == id }
        check(matchesErasureOffer(id, offered, row, removePairing))
        val ids = deviceRegistry.idsOf(id)
        check(ids.none(ble.imuSession::producerBelongsTo))
        files.checkClosed(ids)
        return ids
    }
    var outcome: DeviceErasure? = null
    suspend fun mutate() {
        val ids = identities()
        // The live queues can already be waiting for a writer. Drain them before taking
        // admission, then check the offered identity again before the journal lock.
        val queues = LiveWaiting.Erasure()
        noopApp.sourceCoordinator.deletingReadings(ids, queues) {
            ble.assembly.deletingLiveReadings(ids, offered?.peripheralId, queues) {
                deviceWriter(generation) {
                    check(identities() == ids)
                    outcome = eraseRecordings(files, ids, queues) {
                        if (removePairing) deviceRegistry.forget(id) else deviceRegistry.deleteDeviceData(id)
                    }
                }
            }
        }
    }
    check(noopApp.writerAdmission.isGenerationCurrent(generation) && allowsExternalLiveAccess(noopApp))
    check(com.noop.core.StorePort.ensureStoreOpen())
    try {
        if (removePairing) {
            identities()
            noopApp.retireDevice(id) { mutate() }
        } else noopApp.startupIdentity.withPinMutation { mutate() }
        checkNotNull(outcome)
    } finally {
        refreshActiveDeviceName()
    }
}

internal suspend fun AppViewModel.motionCleanup() = withContext(Dispatchers.IO) {
    ImuSessionFileStore(noopApp).cleanup()
}

internal suspend fun AppViewModel.resolveMotionCleanup(offer: ImuSessionFileStore.Cleanup, generation: Long) =
    withContext(Dispatchers.IO) {
        deviceWriter(generation) { ImuSessionFileStore(noopApp).resolveErasure(offer) }
    }

/**
 * A DISCOVERY-ONLY [StandardHrSource] for the Add-a-strap wizard. It runs its OWN scan and never
 * connects or persists here — the [SourceCoordinator] owns connection once a strap becomes active.
 * Both closures are no-ops; the wizard only reads its `discovered` / `scanning` StateFlows. Mirrors
 * the macOS AddDeviceSheet's throwaway StandardHRSource(persist: { _ in }).
 */
internal fun AppViewModel.makeStrapScannerImpl(): com.noop.ble.StandardHrSource =
    com.noop.ble.StandardHrSource(
        context = appContext,
        deviceId = "scan-preview",
        liveSink = { _, _, _ -> },
        // Discovery-only scanner: nothing is persisted, so the outcome callback never fires.
        persist = { _, _ -> },
        // Route the throwaway scanner's diagnostics into the SAME exported strap log the active path
        // uses (issue #421 parity), so a tester's wizard scan is captured. The source self-prefixes
        // "HR-strap: "; [externalLog] redacts addresses. Privacy-safe: statuses / counts only.
        log = { ble.externalLog(it) },
    )

/**
 * A DISCOVERY-ONLY [com.noop.ble.FtmsSource] for the Add-gym-equipment wizard. Runs its OWN scan and
 * never connects here — the [SourceCoordinator] owns connection once an FTMS machine becomes active.
 * The sinks are no-ops; the wizard only reads its `discovered` / `scanning` StateFlows. Mirrors the
 * macOS AddDeviceWizard's throwaway FTMSSource(feedsLive: false).
 */
internal fun AppViewModel.makeFtmsScannerImpl(): com.noop.ble.FtmsSource =
    com.noop.ble.FtmsSource(
        context = appContext,
        liveSink = { },
        // Wizard scan diagnostics → the SAME exported strap log the active path uses (issue #421).
        // The source self-prefixes "FTMS: "; [externalLog] redacts addresses. Statuses / counts only.
        log = { ble.externalLog(it) },
    )

/**
 * A DISCOVERY-ONLY EXPERIMENTAL [com.noop.ble.HuamiHrSource] for the Add-Amazfit/Mi-Band wizard. Runs
 * its OWN scan and never connects/persists here — the [SourceCoordinator] owns connection once a Huami
 * device becomes active. The sinks are no-ops; the wizard only reads its `discovered` / `scanning`
 * StateFlows. Mirrors the macOS AddDeviceWizard's throwaway HuamiHRSource(feedsLive: false).
 */
internal fun AppViewModel.makeHuamiScannerImpl(): com.noop.ble.HuamiHrSource =
    com.noop.ble.HuamiHrSource(
        context = appContext,
        deviceId = "scan-preview",
        liveSink = { _, _ -> },
        // Wizard scan diagnostics → the SAME exported strap log the active path uses (issue #421).
        // The source self-prefixes "Huami: "; [externalLog] redacts addresses. Statuses / counts only.
        log = { ble.externalLog(it) },
    )

/**
 * Point the WHOOP scan at a specific family, then present nearby straps WITHOUT auto-connecting (the
 * Add-a-device wizard's WHOOP path). [WhoopBleClient.prepareForPresentScan] KEEPS a live same-model
 * connection (#74, the Android half of the v5.2.3 iOS fix: the old unconditional
 * prepareForModelSwitch dropped a live strap mid-session, left it disconnected for good if the wizard
 * was dismissed without picking, and on a 5/MG risked the insufficient-auth re-bond refusal loop) and
 * only idles the engine on a genuine family switch. [WhoopBleClient.scanForWhoops] then takes over
 * the LE scanner in present-mode (accumulate, don't connect) without disturbing the kept link.
 * Mirrors the macOS AppModel.presentWhoopScan + BLEManager.prepareForPresentScan. The persisted
 * family selection is updated too so a later real connect to the chosen strap targets the right
 * family.
 */
internal fun AppViewModel.presentWhoopScanImpl(model: WhoopModel) {
    _selectedModel.value = model
    ble.prepareForPresentScan(model)
    ble.scanForWhoops(model)
}

/**
 * Register a paired device and (optionally) make it the active one — the Add-a-device wizard's single
 * write path. [addPairedDevice] upserts the row; when [makeActive] is true [setActiveDevice] promotes
 * it (which also tells the [SourceCoordinator] the active device changed, so it pins the WHOOP /
 * starts the strap source). Mirrors the macOS AppModel.registerDevice.
 */
internal suspend fun AppViewModel.registerDeviceImpl(device: com.noop.data.PairedDeviceRow, makeActive: Boolean) {
    addPairedDevice(device)
    if (makeActive && !setActiveDevice(device.id)) {
        sayWhatIsStored(device.id, device.peripheralId)
        ble.externalLog("Devices: the device is paired, but it could not be made the active one. Choose it in Paired devices.")
    }
    refreshActiveDeviceName()
}

/**
 * One WHOOP entry (fork): a paired WHOOP that REPLACES the previous strap takes over the one WHOOP
 * entry instead of becoming a second card, so replacing a strap never splits the list or the history.
 * The rule is the core's (`WhoopRowFold.takeOver`, the same the Apple wizard calls); here only the
 * live link follows. [WhoopTakeOver.NO_ENTRY] when there is no WHOOP entry to take over (it was
 * forgotten), and the caller registers the strap's own row as before.
 *
 * Extra WHOOP entries are NOT merged here: merging moves data for good, so it only runs from the
 * Devices offer, after a typed confirmation and a backup.
 */
internal suspend fun AppViewModel.takeOverWhoopEntryImpl(peripheralId: String, model: String, nickname: String?,
                               makeActive: Boolean): WhoopTakeOver {
    val isActive = noopApp.deviceRegistry.all().firstOrNull { it.id == WhoopBleClient.DEFAULT_DEVICE_ID }?.status ==
        com.noop.data.DeviceStatus.active.name
    val outcome = withContext(Dispatchers.IO) {
        noopApp.startupIdentity.withPinMutation {
            com.noop.core.CoreDeviceData.takeOver(peripheralId, model, nickname, makeActive && isActive)
        }
    }
    if (outcome == null) return WhoopTakeOver.FAILED
    if (!outcome.took) return WhoopTakeOver.NO_ENTRY
    // Same id, another strap: no active-device change fires, so the link is re-pointed by hand.
    if (outcome.retarget) {
        noopApp.sourceCoordinator.retargetActiveWhoop()
    } else if (makeActive && !setActiveDevice(WhoopBleClient.DEFAULT_DEVICE_ID)) {
        // The list and the live source change together or not at all, so the device before is still the active one in both.
        sayWhatIsStored(WhoopBleClient.DEFAULT_DEVICE_ID, peripheralId)
        ble.externalLog("Devices: the strap is paired, but it could not be made the active device. Choose it in Paired devices.")
    }
    // Both branches, not one: a takeover always changes which strap the active row names, and the
    // re-target branch is the ordinary case (the WHOOP entry was already active). Refreshing only in
    // the other branch left the published name on its old value for the rest of the process, and the
    // screens that read it then said "connect a wearable" while the strap was streaming.
    refreshActiveDeviceName()
    return WhoopTakeOver.DONE
}

/**
 * Pair the strap the wearer picked out of that question. It takes over the one WHOOP entry, exactly
 * as a strap picked in the Add-a-device wizard does, so the entry names this strap from now on and
 * the scan stops asking. The core falls back to a row of its own when there is no entry to take over.
 */
internal fun AppViewModel.pickStrapImpl(model: WhoopModel, strap: com.noop.ble.WhoopBleClient.DiscoveredWhoop) {
    ble.clearStrapChoice()
    // The row is built by the one builder the pairing screens use (`forgeWhoopRow`), not by hand: a
    // second copy of "what a WHOOP row looks like" drifts from the first, and this one already had a
    // blank advertised name reaching the nickname instead of falling back to brand and model.
    registerWhoopInBackground(
        whoopPairedRow(strap, model, com.noop.domain.GooseSessionClocks.current().nowSec()),
        replaces = true, makeActive = true,
    )
}

/** One WHOOP entry: whether the Devices screen offers to merge extra WHOOP entries, and which strap
 *  would stay connected. Read from the core, which decides it for both platforms. */
internal suspend fun AppViewModel.whoopMergeOfferImpl(): com.noop.core.CoreDeviceData.MergeOffer? = withContext(Dispatchers.IO) {
    com.noop.core.CoreDeviceData.mergeOffer()
}

/**
 * Which strap the user is pairing — drives the scan filter in [connect].
 *
 * Seeded from the family service discovery actually recorded, which `WhoopBleClient.persistSelectedModel`
 * writes for BOTH branches at the moment the WHOOP4 or WHOOP5 service is found on the link. It used
 * to start at a hardcoded WHOOP4 and never consult that value, so an install whose only strap is a
 * 5/MG began every process believing it had a 4.0.
 *
 * That is not a label. This flows into `ble.connect(...)`, which starts a SERVICE-FILTERED scan, so
 * a wrong family makes every scan-based reconnect look for the wrong service and wait
 * `SCAN_FALLBACK_DELAY_MS`, eight seconds, before rotating, with the strap sitting right there.
 */
internal fun AppViewModel.createSelectedModel(): MutableStateFlow<WhoopModel> = MutableStateFlow(
    resolveSelectedModel(noopApp.persistedWhoopModelOrNull(), NoopPrefs.lastDevice(appContext)?.second),
)

internal fun AppViewModel.setSelectedModelImpl(model: WhoopModel) {
    if (model == _selectedModel.value) return
    _selectedModel.value = model
    // Switching straps: forget the saved one so launch auto-reconnect (#67) doesn't target the old strap.
    NoopPrefs.clearLastDevice(appContext)
    // Drop the previous strap's sticky bond/connection so the next scan targets the new family's
    // service and bonds it fresh (lets a user move between a WHOOP 4 and a 5/MG).
    ble.prepareForModelSwitch()
}

/** UI hint only. The chooser re-reads the current registry target before asking Android. */
internal fun AppViewModel.hasCompanionTargetImpl(): Boolean = _activeIsWhoop.value &&
    CompanionBackends.normalizedAddress(
        _activeWhoopPeripheralId.value ?: ble.connectedPeripheralAddress.value
            ?: runCatching { NoopPrefs.lastDevice(appContext)?.first }.getOrNull(),
    ) != null

internal fun AppViewModel.requestCompanionEnableImpl(activity: ComponentActivity) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || activity.isFinishing ||
        !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    ) return
    val companion = noopApp.companion
    val target = noopApp.companionTargetAddress()
    if (target == null || !CompanionBackends.isBonded(activity, target)) {
        companion.refuseEnable()
        return
    }
    if (companion.requestEnable(target) != CompanionEnableStep.NEEDS_CHOOSER) return
    val token = companion.currentPendingToken
    var launcher: ActivityResultLauncher<IntentSenderRequest>? = null
    lateinit var lifecycleObserver: LifecycleEventObserver

    fun release() {
        activity.lifecycle.removeObserver(lifecycleObserver)
        launcher?.unregister()
        launcher = null
    }

    fun fail() {
        release()
        companion.onChooserFailed(target, token)
    }

    // Losing the owner Activity abandons this request, including during recreation.
    lifecycleObserver = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) fail() }
    activity.lifecycle.addObserver(lifecycleObserver)
    AndroidCompanionDeviceBackend.requestAssociation(
        activity = activity,
        address = target,
        onPending = onPending@{ sender ->
            if (!companion.isChooserPending(target, token)) {
                release()
                return@onPending
            }
            if (launcher != null) return@onPending
            if (activity.isFinishing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                target != noopApp.companionTargetAddress() || !CompanionBackends.isBonded(activity, target)
            ) {
                fail()
                return@onPending
            }
            runCatching {
                // Activity results do not carry our token. A unique registry key binds this
                // result to this attempt, even if another request targets the same strap.
                val resultLauncher = activity.activityResultRegistry.register(
                    "companion:${java.util.UUID.randomUUID()}",
                    ActivityResultContracts.StartIntentSenderForResult(),
                ) { result ->
                    release()
                    if (companion.isChooserPending(target, token)) {
                        val granted = !activity.isFinishing && result.resultCode == Activity.RESULT_OK &&
                            target == CompanionBackends.normalizedAddress(CompanionBackends.chooserAddress(result.data)) &&
                            target == noopApp.companionTargetAddress() && CompanionBackends.isBonded(activity, target)
                        companion.onChooserResult(target, granted, token)
                    }
                }
                launcher = resultLauncher
                resultLauncher.launch(IntentSenderRequest.Builder(sender).build())
            }.onFailure { fail() }
        },
        onFailure = ::fail,
    )
}
