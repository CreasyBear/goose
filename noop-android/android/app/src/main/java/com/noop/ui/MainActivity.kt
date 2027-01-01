package com.noop.ui

import com.noop.data.BackupSync
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import com.noop.core.CoreRoomAdoption
import com.noop.core.CoreStoreLatch
import com.noop.core.RestoreWayOut
import com.noop.ui.device.restartGooseApp
import com.noop.readmodel.AdoptionState
import com.noop.allowsExternalLiveAccess
import com.noop.BuildConfig
import com.noop.CrashCapture
import com.noop.NoopApplication
import com.noop.R
import com.noop.biohack.format.anyoneCanRead
import com.noop.core.runCatchingCancellable
import com.noop.data.DemoSeeder
import com.noop.data.WhoopRepository
import com.noop.domain.AppLanguagePrefs
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseNumeralStyle
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.ProvideGooseNumeralStyle
import com.noop.ui.device.DataUpdateScreen
import com.noop.ui.device.GooseArrivalGate
import com.noop.ui.device.GooseArrivalState
import com.noop.ui.device.gooseSourceBackend
import com.noop.ui.device.WhatsNewSheet
import com.noop.push.SelfHostedPushScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Single-activity host. Requests the runtime BLE permissions the strap connection
 * needs, then renders the Compose tree under [GooseTheme]. The design system is
 * dark-only, so we draw edge-to-edge over the void canvas [com.noop.ui.designsystem.GooseTokens.surfaceCanvas].
 */
class MainActivity : ComponentActivity() {
    private val adoption: AdoptionHost by viewModels()
    private val sample = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) {
        val owner = (application as NoopApplication).writerAdmission
        if (!owner.isQuarantined) lifecycleScope.launch(Dispatchers.IO) {
            owner.admit(com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION) { owner.advanceGeneration() }
        }
    }

    internal val appLock = PhoneAppLock(this) { showGoose() }
    private var contentStarted = false
    private var legacyCompanionContext: Context? = null
    private val gooseDeepLinks: GooseDeepLinkBus by viewModels()

    override fun attachBaseContext(newBase: Context) {
        val localized = AppLanguagePrefs.wrap(newBase)
        // Android 12's chooser casts the manager's outer context to Activity. The locale
        // configuration context has its own outer context, unlike the original Activity base.
        if (localized !== newBase && Build.VERSION.SDK_INT in Build.VERSION_CODES.S..Build.VERSION_CODES.S_V2) {
            legacyCompanionContext = newBase
        }
        super.attachBaseContext(localized)
    }

    override fun getSystemService(name: String): Any? =
        if (name == Context.COMPANION_DEVICE_SERVICE && legacyCompanionContext != null) {
            legacyCompanionContext?.getSystemService(name)
        } else {
            super.getSystemService(name)
        }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isFinishing) return
        setIntent(intent)
        acceptLink()
        if (!appLock.locked) showGoose()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // SINGLE_TOP can create a second live host above SampleActivity in the same
        // task. Sample runs in another process, so even a current generation cannot
        // tell us it is on top. Leave the task and the root's pending links intact.
        if (intent.action == Intent.ACTION_VIEW && !isTaskRoot) {
            finish()
            return
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        gooseDeepLinks.attach(noBackupFilesDir, (application as NoopApplication).writerAdmission)
        appLock.create()
        gooseDeepLinks.unlocked.value = !appLock.locked
        if (savedInstanceState == null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) acceptLink()
        if (!appLock.locked) showGoose()
    }

    private fun acceptLink() {
        if (intent.action != Intent.ACTION_VIEW) return
        gooseDeepLinks.accept(intent)
        setIntent(Intent(Intent.ACTION_MAIN))
    }

    override fun onStart() {
        super.onStart()
        appLock.start()
    }

    override fun onStop() {
        appLock.stop()
        gooseDeepLinks.unlocked.value = !appLock.locked
        super.onStop()
    }

    override fun onDestroy() {
        appLock.destroy()
        super.onDestroy()
    }

    private fun showGoose() {
        gooseDeepLinks.unlocked.value = true
        if (contentStarted) return
        contentStarted = true
        // NOTE: `crash` stays RAW here on purpose. acknowledge() fingerprints what it is given, and
        // pendingCrash() fingerprints the stored file — hand it redacted text and the two hashes never
        // match, so the screen would reappear on every launch forever, which is precisely the loop the
        // fingerprint exists to prevent. Masking happens where it is SHOWN and COPIED, inside the screen.
        CrashCapture.pendingCrash(this)?.let { crash ->
            setContent {
                GooseTheme {
                    CrashRecoveryScreen(
                        crash = crash,
                        onContinue = {
                            if (CrashCapture.pendingCrash(this) == crash) CrashCapture.acknowledge(this, crash)
                            (application as NoopApplication).crashAcknowledged()
                            recreate()
                        },
                    )
                }
            }
            return
        }
        val app = application as NoopApplication
        if (app.writerAdmission.isQuarantined || RestoreWayOut.hold.value != null) {
            setContent { GooseTheme { StartupRecovery() } }
            return
        }
        if (adoption.started || !app.adoptionReady || CoreRoomAdoption.pending(this)) {
            setContent {
                GooseTheme {
                    val state = adoption.state
                    when (state) {
                        AdoptionState.Open -> LaunchedEffect(Unit) { openShell() }
                        AdoptionState.Restart -> LaunchedEffect(Unit) { restartGooseApp(app) }
                        else -> androidx.compose.runtime.key(adoption.attemptNumber) {
                            DataUpdateScreen(
                                status = if (state == AdoptionState.Failed) RecoveryRead.Status.Failed else RecoveryRead.Status.Working,
                                onRetry = { generation -> adoption.attempt(app, generation) },
                            )
                        }
                    }
                }
            }
            if (!adoption.started) adoption.attempt(app, app.writerAdmission.currentGeneration())
            return
        }
        openShell()
    }

    private fun onLiveEntry() {
        if (!allowsExternalLiveAccess(this)) return
        // Demo build only: preload a full synthetic dataset so every screen is populated
        // out of the box (no strap, no import). No-op once seeded; never runs on the full app.
        if (BuildConfig.ENABLE_DEMO) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { DemoSeeder.seedIfEmpty(WhoopRepository.from(applicationContext)) }
                // Also seed a 2nd PAIRED device (Polar H10) so the Devices screen shows WHOOP (Active)
                // + a paired strap out of the box. No-op once seeded / if a real pairing exists.
                runCatching {
                    DemoSeeder.seedDemoDeviceIfNeeded((application as NoopApplication).deviceRegistry)
                }
            }
        }

        // No permission prompt at launch. Bluetooth is asked for at the moment a strap is paired
        // (rememberRequestScan on the Devices screen), Health Connect when its source row is tapped, and
        // notifications where the background keep-alive is switched on.

        val safeMode = CrashCapture.isSafeMode(this)
        com.noop.stability.GooseSchedulerPolicy.silenceQuarantinedSchedulers(applicationContext)

        // Re-arm the daily debug export (#510) so its schedule self-heals after a reboot or app update
        // (WorkManager is KEEP, so this is a no-op when already scheduled, and cancels itself when the
        // feature is off). Wrapped because a WorkManager hiccup must never block launch.
        if (!safeMode) runCatching { DebugExportScheduler.reschedule(applicationContext) }

        // Backup & Sync (#791): self-heal the daily auto-backup schedule (no-op when off / no folder),
        // and run a DEFERRED on-launch catch-up backup. Must-fix #4: the catch-up is gated on the toggle
        // being ON, runs fully off the main thread on Dispatchers.IO, and is launched AFTER the
        // launch-critical setup so a 100MB+ whole-DB zip can never block app startup. Cheap (two prefs
        // reads) when the feature is off, which is the default.
        if (!safeMode) {
            runCatching { BackupSync.reschedule(applicationContext) }
            runCatching { BackupSync.enqueueCatchUpIfDue(applicationContext) }
        }

        // Experimental self-hosted push (quarantined in Goose).
        if (com.noop.stability.GooseSchedulerPolicy.decide(
                com.noop.stability.GooseSchedulerPolicy.SchedulerId.SELF_HOSTED_PUSH,
                safeMode,
            ) == com.noop.stability.GooseSchedulerPolicy.Directive.SCHEDULE
        ) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { SelfHostedPushScheduler.enqueueLaunchCatchUp(applicationContext) }
            }
        }

        // W6.2 F14: Decode optional profile photo & background image asynchronously on Dispatchers.IO
        // so first composition is never blocked by multi-megapixel JPEG decodes on the Main Thread.
        if (!safeMode) {
            ProfileAvatarStore.loadAsync(this, lifecycleScope)
            BackgroundImageStore.loadAsync(this, lifecycleScope)
        }
    }

    private fun openShell() {
        setContent {
            GooseTheme {
                NoopRoot(gooseDeepLinks, ::onLiveEntry) {
                    val owner = (application as NoopApplication).writerAdmission
                    lifecycleScope.launch {
                        val entered = kotlinx.coroutines.withContext(Dispatchers.IO) {
                            owner.admit(com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION, owner.currentGeneration()) {
                                owner.advanceGeneration()
                            }
                        }
                        if (entered is com.noop.ProcessWriterAdmission.AdmissionResult.Executed &&
                            owner.isGenerationCurrent(entered.value)) sample.launch(SampleActivity.intent(this@MainActivity))
                    }
                }
                // Above every screen: once a restore may replace the core's data, nothing but a restart (CoreStoreLatch).
                com.noop.ui.device.CoreStoreRestartSurface()
            }
        }
    }
}

internal fun adoptionState(outcome: CoreRoomAdoption.Outcome): AdoptionState = when (outcome) {
    CoreRoomAdoption.Outcome.NotNeeded -> AdoptionState.Open
    is CoreRoomAdoption.Outcome.Adopted -> AdoptionState.Restart
    is CoreRoomAdoption.Outcome.Failed -> AdoptionState.Failed
}

/** Rotation must rejoin the same import, including the interval after the old file moved. */
internal class AdoptionHost : androidx.lifecycle.ViewModel() {
    var state by mutableStateOf(AdoptionState.Working)
        private set
    var attemptNumber by mutableStateOf(0)
        private set
    val started get() = attemptNumber != 0

    fun attempt(app: NoopApplication, generation: Long) {
        val owner = app.writerAdmission
        if ((started && state != AdoptionState.Failed) || !owner.isGenerationCurrent(generation)) return
        app.adoptionResolved(false)
        attemptNumber++
        state = AdoptionState.Working
        viewModelScope.launch {
            val result = runCatchingCancellable {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    owner.admit(com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION, generation) {
                        check(RestoreWayOut.hold.value == null && owner.isStartupBarrierOpen)
                        CoreRoomAdoption.adoptIfNeeded(app)
                    }
                }
            }.getOrNull()
            state = if (result is com.noop.ProcessWriterAdmission.AdmissionResult.Executed &&
                owner.isGenerationCurrent(generation) && !owner.isQuarantined && RestoreWayOut.hold.value == null
            ) adoptionState(result.value) else AdoptionState.Failed
            app.adoptionResolved(state == AdoptionState.Open)
        }
    }
}

@Composable
private fun StartupRecovery() {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val hold by RestoreWayOut.hold.collectAsStateWithLifecycle()
    val current = hold
    val latch by CoreStoreLatch.process.state.collectAsStateWithLifecycle()
    var checked by remember { mutableStateOf(false) }
    LaunchedEffect(latch) {
        if (latch == CoreStoreLatch.State.Open && RestoreWayOut.hold.value == null) RestoreWayOut.look(context)
        checked = true
    }
    when {
        latch != CoreStoreLatch.State.Open -> com.noop.ui.device.CoreStoreRestartSurface()
        current != null -> androidx.compose.runtime.key(current) {
            val session = com.noop.ui.device.rememberEntrySession()
            var sent by remember(session) { mutableStateOf(false) }
            com.noop.ui.device.RestoreHoldPage(current, scope) {
                if (!sent && session.current() && RestoreWayOut.hold.value == current) {
                    sent = true
                    restartGooseApp(context)
                }
            }
        }
        checked -> com.noop.ui.device.GooseStoreUnavailable(onRestart = { restartGooseApp(context) })
    }
}

@Composable
private fun CrashRecoveryScreen(crash: String, onContinue: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    // On the user's own phone the page shows what happened, with strap numbers and addresses masked. What Copy takes is made to leave the
    // phone, so it is the same as every other way out of a crash: no words of the error. A crash that an older build wrote has none to give.
    val context = LocalContext.current
    val leaves = remember(crash) { CrashCapture.forSharing(context) }
    val shown = remember(crash) { com.noop.ble.redactStrapLogPii(crash) }
    com.noop.ui.device.CrashRecoveryContent(
        RecoveryRead.Crash(stringResource(R.string.crash_recovery_title), stringResource(R.string.crash_recovery_body),
            shown, stringResource(R.string.crash_recovery_copy), leaves != null, stringResource(R.string.crash_recovery_continue)),
        onCopy = { leaves?.let { clipboard.setText(AnnotatedString(it)) } },
        onContinue = onContinue,
    )
}

// MARK: - Arrival and changelog gating
//
// What a start of the app shows is decided in one place, `gooseArrival` (device/OnboardingScreen.kt): the canvas while
// the stores answer, the unavailable state, the one-screen Setup, or the Goose shell. Consent and Setup completion are
// read once into `GooseArrivalState` and change only through a synchronous `commit()` that reached disk.
//
// The changelog flag is separate: an onboarded user whose stored version is behind the current one sees "What's New"
// once, over the live shell. Finishing Setup records the current version, so a new user is not shown it as well.

/** How often a dose journal that was only in use is asked for again while its card stands. The core waits for it each time too. */
private const val JOURNAL_IN_USE_ASK_MS = 5_000L

/**
 * Root gate around [GooseRoot]: Setup or the shell by [GooseArrivalGate], and the changelog sheet over the shell.
 * Nothing here asks the system for a permission; each source row does that itself, after its own tap.
 */
@Composable
private fun NoopRoot(gooseDeepLinks: GooseDeepLinkBus, onLiveEntry: () -> Unit, enterSample: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { NoopPrefs.of(context) }
    val app = context.applicationContext as NoopApplication
    val failedGeneration by app.writerAdmission.generationFailure.collectAsStateWithLifecycle()
    if (failedGeneration) {
        StartupRecovery()
        return
    }
    val launch: LaunchViewModel = viewModel()
    val identityReady by app.startupIdentityReady.collectAsStateWithLifecycle()
    var startupFailed by remember { mutableStateOf(app.startupScoringBarrier.isFailed) }
    LaunchedEffect(app) {
        startupFailed = runCatchingCancellable { app.startupScoringBarrier.await() }.isFailure
    }
    val mode by app.writerAdmission.sessionMode.collectAsStateWithLifecycle()
    val sampleActive = mode == com.noop.ProcessWriterAdmission.SessionMode.EPHEMERAL_SAMPLE
    val arrival = remember { GooseArrivalState(prefs) }
    // Only what the gate draws, from its value now: a normal start never changes it; the flow ends once the store opens.
    val storeUnavailable by remember { com.noop.core.CoreStoreAvailability.processUnavailable() }
        .collectAsStateWithLifecycle(remember { com.noop.core.CoreStoreAvailability.processUnavailableNow() })
    val journalHold by remember { com.noop.data.GooseStoreGateway.journalHoldFlow() }.collectAsStateWithLifecycle()
    val journalStart by remember { com.noop.data.GooseStoreGateway.journalStartFlow() }.collectAsStateWithLifecycle()
    val restoreHold by com.noop.core.RestoreWayOut.hold.collectAsStateWithLifecycle()
    val latch by CoreStoreLatch.process.state.collectAsStateWithLifecycle()
    val blocked = latch != CoreStoreLatch.State.Open || restoreHold != null
    // Keep a user-initiated restore alive across the transient restoring latch.
    val safeBackup = if (CrashCapture.isSafeMode(context) && !sampleActive) {
        com.noop.ui.device.rememberGooseBackupActions()
    } else null
    // Whether the dose journal opens is decided here, before any page of the app reads it: what stops it is the card's, and
    // no reader has to meet it first. It waits for the start-up barrier, which a restore holds while it replaces the store.
    LaunchedEffect(blocked, storeUnavailable, identityReady, sampleActive) {
        if (!blocked && !storeUnavailable && identityReady && !sampleActive) com.noop.data.GooseStoreGateway.decideJournal(context)
    }
    // One that ends by itself is asked again while its card stands: the pages that would have asked are not there.
    val opensByItself = !blocked && journalHold?.opensByItself == true
    LaunchedEffect(opensByItself) {
        while (opensByItself) {
            kotlinx.coroutines.delay(JOURNAL_IN_USE_ASK_MS)
            com.noop.data.GooseStoreGateway.decideJournal(context)
        }
    }
    if (blocked) {
        if (restoreHold != null && latch == CoreStoreLatch.State.Open) StartupRecovery()
        return
    }
    if (startupFailed && !identityReady) {
        com.noop.ui.device.GooseStoreUnavailable(
            onRestart = { restartGooseApp(context) },
            onRetry = { generation ->
                val writer = app.writerAdmission
                if (!writer.isGenerationCurrent(generation) || writer.isQuarantined) false
                else {
                    app.startupScoringBarrier.retry(app.appIoScope).await()
                    startupFailed = false
                    writer.isGenerationCurrent(generation) && !writer.isQuarantined
                }
            },
        )
        return
    }
    // AppViewModel starts live observers in init. Resolve the journal before constructing it.
    if (!storeUnavailable && !sampleActive && (!identityReady || (journalStart == com.noop.biohack.JournalStart.Asking && journalHold == null))) {
        var slow by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(com.noop.ui.device.GOOSE_ARRIVAL_SLOW_MS)
            slow = true
        }
        Box(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceCanvas)
            .testTag(com.noop.ui.device.GOOSE_ARRIVAL_HOLD_TAG), contentAlignment = Alignment.Center) {
            if (slow) com.noop.ui.designsystem.CoreText(com.noop.ui.device.GooseArrivalCopy.OPENING,
                size = 15, color = GooseTheme.tokens.textPrimary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        return
    }
    if (journalStart == com.noop.biohack.JournalStart.NoAnswer || (storeUnavailable && journalHold != null)) {
        com.noop.ui.device.GooseStoreUnavailable(onRestart = { restartGooseApp(context) })
        return
    }
    val heldJournal = journalHold
    if (heldJournal != null && !storeUnavailable) {
        com.noop.ui.device.JournalHoldPage(heldJournal, androidx.compose.runtime.rememberCoroutineScope())
        return
    }
    if (!storeUnavailable && safeBackup != null) {
        SafeModeLaunch(safeBackup)
        return
    }

    val onboarded = arrival.onboarded
    // Read again when Setup finishes: finishing it records the current version in the same write.
    var lastSeenChangelog by remember(onboarded) {
        mutableStateOf(prefs.getString(NoopPrefs.KEY_LAST_SEEN_CHANGELOG, "") ?: "")
    }

    val presence = when {
        sampleActive || storeUnavailable || !identityReady || journalStart != com.noop.biohack.JournalStart.Known ->
            LocalDataPresence.Loading
        !arrival.consentAccepted -> LocalDataPresence.ConsentRequired
        onboarded -> LocalDataPresence.Loading
        else -> launch.hasAnyLocalData.collectAsStateWithLifecycle().value
    }
    val backend = remember(launch) { gooseSourceBackend(launch) }
    val whatsNewOpen = onboarded && arrival.consentAccepted && !sampleActive && lastSeenChangelog != AppChangelog.CURRENT_VERSION

    GooseArrivalGate(
        state = arrival, presence = presence, sampleActive = sampleActive, backend = backend,
        storeUnavailable = storeUnavailable,
        journalHold = journalHold,
        journalStart = journalStart,
        restoreHold = restoreHold,
        // The sample person, in a process of its own: the app's own code on their journal and strap data.
        onEnterSample = enterSample,
        onRetry = launch::retryLocalDataPresence,
        onExitSample = { backend.scope.launch { runCatchingCancellable { com.noop.ui.today.GooseSampleSandbox(app.writerAdmission).exit() } } },
    ) { entry ->
        if (sampleActive) {
            com.noop.ui.device.GooseSampleWayOut(onExit = { entry.onExitSample?.invoke() }) {}
            return@GooseArrivalGate
        }
        val appViewModel = launch.liveViewModel() ?: return@GooseArrivalGate
        androidx.compose.runtime.DisposableEffect(launch) {
            onDispose {
                if ((context as? android.app.Activity)?.isChangingConfigurations != true) launch.closeLive()
            }
        }
        LaunchedEffect(appViewModel) {
            app.startLiveIfAllowed()
            if (allowsExternalLiveAccess(app)) {
                com.noop.widget.DoseDueLoop.requestReconcile(app)
                onLiveEntry()
            }
        }
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        androidx.compose.runtime.DisposableEffect(lifecycleOwner, appViewModel, storeUnavailable) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME && allowsExternalLiveAccess(context)) {
                    appViewModel.ble.onForeground()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        // Seed the current What's New into the Updates inbox ONCE per version (idempotent, tracks the last
        // seeded version), for onboarded users only so a brand-new user's first run isn't pre-populated. The
        // bell in the Today header surfaces it; the inbox row deep-links to the full changelog read.
        LaunchedEffect(onboarded, arrival.consentAccepted) {
            if (onboarded && arrival.consentAccepted) UpdateStore.from(context).seedWhatsNewIfNeeded()
            // #1659: a sideloaded build has no store to update it, so the most NOOP can do is NOTICE a
            // release and say so in the same inbox. On by default and switchable off in Settings — see
            // UpdateAvailability.DEFAULT_ENABLED.
            //
            // Gated on Setup AND consent, matching both Swift hooks: a default-on check must not reach the
            // network during first run, nor while a returning user is looking at a re-prompted clickwrap.
            // Both are keys, so the check runs when the later of the two lands; `runIfDue` is its own guard
            // against running twice.
            if (onboarded && arrival.consentAccepted && !CrashCapture.isSafeMode(context)) {
                com.noop.update.UpdateWatch.runIfDue(context, BuildConfig.VERSION_NAME)
            }
        }

        // The native Goose shell; if they've updated since last launch (stored version behind current), "What's New"
        // shows once over it.
        val recentDays by appViewModel.recentDays.collectAsStateWithLifecycle()
        var reportedFullyDrawn by remember { mutableStateOf(false) }
        LaunchedEffect(recentDays.isNotEmpty()) {
            if (!reportedFullyDrawn && (recentDays.isNotEmpty() || !BuildConfig.ENABLE_DEMO)) {
                androidx.compose.runtime.withFrameNanos { }
                reportedFullyDrawn = true
                (context as? android.app.Activity)?.let { act -> runCatching { act.reportFullyDrawn() } }
            }
        }
        val numeralTabular by NoopPrefs.numeralStyleTabularFlow(context.applicationContext)
            .collectAsStateWithLifecycle(NoopPrefs.numeralStyleTabular(context.applicationContext))
        GooseTheme {
            ProvideGooseNumeralStyle(if (numeralTabular) GooseNumeralStyle.TABULAR else GooseNumeralStyle.DOT_MATRIX) {
                com.noop.ui.GooseRoot(
                    viewModel = appViewModel,
                    deepLinks = gooseDeepLinks,
                    externalModalOpen = whatsNewOpen,
                    entry = entry,
                )
            }
        }

        if (whatsNewOpen) {
            val markSeen = {
                prefs.edit().putString(NoopPrefs.KEY_LAST_SEEN_CHANGELOG, AppChangelog.CURRENT_VERSION).apply()
                lastSeenChangelog = AppChangelog.CURRENT_VERSION
            }
            Dialog(onDismissRequest = markSeen, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                com.noop.ui.designsystem.GooseTheme { WhatsNewSheet(onClose = markSeen) }
            }
        }
    }
}

/** Safe Mode keeps backup and crash recovery available without constructing the live shell. */
@Composable
private fun SafeModeLaunch(backup: com.noop.ui.device.GooseBackupActions) {
    val context = LocalContext.current
    var showBackup by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (showBackup) {
        androidx.activity.compose.BackHandler { showBackup = false }
        com.noop.ui.designsystem.GooseUtilityScreen(title = "Backup & Restore", onBack = { showBackup = false }) {
            item {
                BackupPage(DataSettingsRead(
                    detail = "Save your days, settings and dose journal when available. ${com.noop.biohack.format.GooseFormatter.anyoneCanRead}",
                    enabled = true,
                )) { intent ->
                    when (intent) {
                        BackupPageIntent.Export -> backup.export()
                        BackupPageIntent.Restore -> backup.import()
                    }
                }
            }
        }
        return
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var log by remember { mutableStateOf<com.noop.CrashLog?>(null) }
    com.noop.ui.designsystem.components.GooseSettingsPage(
        header = com.noop.ui.designsystem.components.GooseHeader(title = "Goose"),
        sections = emptyList(),
        card = {
            com.noop.ui.device.GooseSafeModeStatus(
                onOpenBackup = { showBackup = true },
                onViewCrashLog = {
                    scope.launch { log = kotlinx.coroutines.withContext(Dispatchers.IO) { CrashCapture.read(context) } }
                },
                onExitSafeMode = {
                    CrashCapture.clearSafeMode(context)
                    (context as? android.app.Activity)?.recreate()
                },
            )
        },
    )
    log?.let { com.noop.ui.device.GooseCrashLogSheet(it) { log = null } }
}
