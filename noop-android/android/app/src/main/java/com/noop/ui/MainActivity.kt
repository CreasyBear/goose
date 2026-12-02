package com.noop.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noop.BuildConfig
import com.noop.CrashCapture
import com.noop.NoopApplication
import com.noop.R
import com.noop.data.DemoSeeder
import com.noop.data.WhoopRepository
import com.noop.prefs.NoopPrefs
import com.noop.push.SelfHostedPushScheduler
import com.noop.ui.goose.GooseDeepLinkBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Single-activity host. Requests the runtime BLE permissions the strap connection
 * needs, then renders the Compose tree under [NoopTheme]. The design system is
 * dark-only, so we draw edge-to-edge over the near-black [Palette.surfaceBase].
 */
class MainActivity : ComponentActivity() {
    private companion object {
        /** Set when this process's Room adoption failed, so the app opens; the next start tries again. */
        @Volatile var skipRoomAdoption = false
    }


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

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            // Permission results flow back into the BLE client's own runtime checks;
            // the UI simply reflects connection state. No blocking here.
        }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        com.noop.notif.SessionRatingNavigation.accept(intent)
        gooseDeepLinks.accept(intent)
        if (BuildConfig.ENABLE_DEMO) {
            intent.getStringExtra("goose_demo_pk_scenario")?.let { code ->
                lifecycleScope.launch(Dispatchers.IO) {
                    com.noop.ui.goose.seedDemoPkScenarioOffMain(applicationContext, code)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.noop.notif.SessionRatingNavigation.accept(intent)
        if (savedInstanceState == null) gooseDeepLinks.accept(intent)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // NOTE: `crash` stays RAW here on purpose. acknowledge() fingerprints what it is given, and
        // pendingCrash() fingerprints the stored file — hand it redacted text and the two hashes never
        // match, so the screen would reappear on every launch forever, which is precisely the loop the
        // fingerprint exists to prevent. Masking happens where it is SHOWN and COPIED, inside the screen.
        CrashCapture.pendingCrash(this)?.let { crash ->
            setContent {
                NoopTheme {
                    CrashRecoveryScreen(
                        crash = crash,
                        onContinue = {
                            CrashCapture.acknowledge(this, crash)
                            recreate()
                        },
                    )
                }
            }
            return
        }
        // Fork (DX23876), Android without Room: an earlier build's Room store is handed to the core once, before
        // any screen reads, and the app restarts so every part of it opens on the adopted store.
        if (!skipRoomAdoption && com.noop.core.CoreRoomAdoption.pending(this)) {
            setContent { NoopTheme { DataUpdateScreen() } }
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val outcome = com.noop.core.CoreRoomAdoption.adoptIfNeeded(applicationContext)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (outcome is com.noop.core.CoreRoomAdoption.Outcome.Adopted) {
                        val ctx = applicationContext
                        ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
                            ?.let { ctx.startActivity(it) }
                        Runtime.getRuntime().exit(0)
                    } else {
                        // A failed adoption keeps the Room file for the next start; the app opens meanwhile.
                        android.util.Log.e("MainActivity", "Room adoption did not finish: $outcome")
                        skipRoomAdoption = true
                        recreate()
                    }
                }
            }
            return
        }
        // Load the saved "Card transparency" so every frosted card renders at the chosen opacity from launch.
        CardAppearance.init(this)

        // Demo build only: preload a full synthetic dataset so every screen is populated
        // out of the box (no strap, no import). No-op once seeded; never runs on the full app.
        if (BuildConfig.ENABLE_DEMO) {
            val pkScenario = intent?.getStringExtra("goose_demo_pk_scenario")
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { DemoSeeder.seedIfEmpty(WhoopRepository.from(applicationContext)) }
                // Also seed a 2nd PAIRED device (Polar H10) so the Devices screen shows WHOOP (Active)
                // + a paired strap out of the box. No-op once seeded / if a real pairing exists.
                runCatching {
                    DemoSeeder.seedDemoDeviceIfNeeded((application as NoopApplication).deviceRegistry)
                }
                if (pkScenario != null) {
                    com.noop.ui.goose.seedDemoPkScenarioOffMain(applicationContext, pkScenario)
                }
            }
        }

        // Only pre-warm permissions at launch for already-onboarded users. First-run onboarding
        // requests each permission at the step that explains it, Bluetooth when the Connect step
        // appears, notifications when it enables the background keep-alive, so the OS prompt never
        // lands before the screen that justifies it.
        if (NoopPrefs.of(this).getBoolean(NoopPrefs.KEY_ONBOARDED, false)) {
            requestBlePermissions()
        }

        val gooseMode = com.noop.ui.goose.GooseUi.enabled(this, intent)
        val safeMode = CrashCapture.isSafeMode(this)
        if (gooseMode) {
            com.noop.stability.GooseSchedulerPolicy.silenceQuarantinedSchedulers(applicationContext)
        }

        // Re-arm the daily debug export (#510) so its schedule self-heals after a reboot or app update
        // (WorkManager is KEEP, so this is a no-op when already scheduled, and cancels itself when the
        // feature is off). Wrapped because a WorkManager hiccup must never block launch.
        runCatching { DebugExportScheduler.reschedule(applicationContext) }

        // K5: self-heal the scheduled Coach morning-brief job (quarantined in Goose UI mode).
        if (com.noop.stability.GooseSchedulerPolicy.decide(
                com.noop.stability.GooseSchedulerPolicy.SchedulerId.COACH_BRIEF,
                gooseMode,
                safeMode,
            ) == com.noop.stability.GooseSchedulerPolicy.Directive.SCHEDULE
        ) {
            runCatching { CoachBriefScheduler.reschedule(applicationContext) }
        }

        // Coach daily check-in and plan reminders (quarantined in Goose UI mode).
        if (com.noop.stability.GooseSchedulerPolicy.decide(
                com.noop.stability.GooseSchedulerPolicy.SchedulerId.COACH_REMINDERS,
                gooseMode,
                safeMode,
            ) == com.noop.stability.GooseSchedulerPolicy.Directive.SCHEDULE
        ) {
            lifecycleScope.launch(Dispatchers.IO) { runCatching { CoachReminders.refreshOnLaunch(applicationContext) } }
        }

        // Backup & Sync (#791): self-heal the daily auto-backup schedule (no-op when off / no folder),
        // and run a DEFERRED on-launch catch-up backup. Must-fix #4: the catch-up is gated on the toggle
        // being ON, runs fully off the main thread on Dispatchers.IO, and is launched AFTER the
        // launch-critical setup so a 100MB+ whole-DB zip can never block app startup. Cheap (two prefs
        // reads) when the feature is off, which is the default.
        runCatching { BackupSync.reschedule(applicationContext) }
        runCatching { BackupSync.enqueueCatchUpIfDue(applicationContext) }

        // Experimental self-hosted push (quarantined in Goose UI mode).
        if (com.noop.stability.GooseSchedulerPolicy.decide(
                com.noop.stability.GooseSchedulerPolicy.SchedulerId.SELF_HOSTED_PUSH,
                gooseMode,
                safeMode,
            ) == com.noop.stability.GooseSchedulerPolicy.Directive.SCHEDULE
        ) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { SelfHostedPushScheduler.enqueueLaunchCatchUp(applicationContext) }
            }
        }

        // Load the Light/Dark/System + chart-colour preferences before first composition so the theme
        // and chart ramps are correct from the very first frame (no flash).
        AppearancePrefs.load(this)
        ChartStylePrefs.load(this)
        AccentPrefs.load(this)   // chrome accent colour (mint / WHOOP blue / custom), live snapshot state
        // W6.2 F14: Decode optional profile photo & background image asynchronously on Dispatchers.IO
        // so first composition is never blocked by multi-megapixel JPEG decodes on the Main Thread.
        ProfileAvatarStore.loadAsync(this, lifecycleScope)
        BackgroundImageStore.loadAsync(this, lifecycleScope)
        BottomBarStyleStore.load(this)   // #1836: bottom-bar layout choice, default the shipped slot

        setContent {
            NoopTheme {
                NoopRoot(gooseDeepLinks)
            }
        }
    }

    /** Request the BLE permissions appropriate to the running OS version. */
    private fun requestBlePermissions() {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Android 12+: granular Bluetooth permissions.
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                // Pre-12: location is required for BLE scanning.
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

        if (needed.isNotEmpty()) permissionLauncher.launch(needed)
    }
}

@Composable
private fun CrashRecoveryScreen(crash: String, onContinue: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    // Masked for the two paths that leave the device — the visible trace and the clipboard. The stored
    // file stays verbatim for anything that needs it, and the acknowledgement fingerprint is taken on
    // the raw text by the caller. redactStrapLogPii is the same sink the strap log and the test bundle
    // use (BLE MACs and WHOOP serials) and is documented as total, so it cannot throw here. A BLE
    // exception carrying a device address is exactly its shape, and this screen's copy button exists
    // to paste into public bug reports.
    val shown = remember(crash) { com.noop.ble.redactStrapLogPii(crash) }
    Surface(Modifier.fillMaxSize(), color = Palette.surfaceBase) {
        Column(
            Modifier.padding(horizontal = 20.dp, vertical = 32.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.crash_recovery_title), style = NoopType.title1, color = Palette.textPrimary)
            Text(stringResource(R.string.crash_recovery_body), style = NoopType.body, color = Palette.textSecondary)
            Button(onClick = { clipboard.setText(AnnotatedString(shown)) }) {
                Text(stringResource(R.string.crash_recovery_copy))
            }
            Button(onClick = onContinue) {
                Text(stringResource(R.string.crash_recovery_continue))
            }
            SelectionContainer {
                Text(shown, style = NoopType.caption, color = Palette.textSecondary)
            }
        }
    }
}

internal fun appLaunchIntent(context: Context): Intent =
    context.packageManager.getLaunchIntentForPackage(context.packageName)
        ?.apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
        }
        ?: Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
        }

// MARK: - First-run / changelog gating (mirrors macOS ContentView.swift)
//
// Two persisted flags decide what the user sees on launch, exactly like the macOS
// ZStack-over-RootView:
//   • "noop.onboarded"               (Boolean, default false)
//   • "noop.lastSeenChangelogVersion" (String,  default "")
//
// Gate:
//   !onboarded                              → OnboardingScreen. On finish, mark onboarded
//                                             AND set lastSeen = CURRENT_VERSION, so a brand-new
//                                             user who just read the expectations doesn't ALSO
//                                             get the changelog popped at them.
//   onboarded && lastSeen != CURRENT_VERSION → existing user who updated: show WhatsNewSheet once,
//                                             over the live AppRoot, until they dismiss it.
//
// SharedPreferences isn't reactive, so each value is read once into a remembered
// mutableState and writes go through .edit().apply() + a state update to recompose.

/**
 * Root gate around [AppRoot]. Reads the two prefs once, then renders onboarding,
 * the changelog sheet, or just the app shell, updating both the store and local
 * state on each transition.
 */
@Composable
private fun NoopRoot(gooseDeepLinks: GooseDeepLinkBus) {
    val context = LocalContext.current
    val prefs = remember { NoopPrefs.of(context) }
    val appViewModel: AppViewModel = viewModel()

    // #267: app-wide "came to foreground" hook, mirrors the iOS/macOS scenePhase == .active trigger.
    // requestSync(FOREGROUND) is a safe no-op when nothing's connected/bonded yet (e.g. during
    // onboarding), so this is placed above the onboarding/terms gates rather than duplicated below them.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, appViewModel) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                appViewModel.ble.onForeground()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var onboarded by remember {
        mutableStateOf(prefs.getBoolean(NoopPrefs.KEY_ONBOARDED, false))
    }
    var lastSeenChangelog by remember {
        mutableStateOf(prefs.getString(NoopPrefs.KEY_LAST_SEEN_CHANGELOG, "") ?: "")
    }

    // Seed the current What's New into the Updates inbox ONCE per version (idempotent, tracks the last
    // seeded version), for onboarded users only so a brand-new user's first run isn't pre-populated. The
    // bell in the Today header surfaces it; the inbox row deep-links to the full changelog read.
    LaunchedEffect(onboarded) {
        if (onboarded) UpdateStore.from(context).seedWhatsNewIfNeeded()
        // #1659: a sideloaded build has no store to update it, so the most NOOP can do is NOTICE a
        // release and say so in the same inbox. On by default and switchable off in Settings — see
        // UpdateAvailability.DEFAULT_ENABLED.
        //
        // Gated on onboarding AND terms, matching both Swift hooks: a default-on check must not reach the
        // network during first run, nor while a returning user is looking at a re-prompted clickwrap —
        // the Terms gate below sits AFTER this effect, so `onboarded` alone would not have held it back.
        // Read from prefs rather than the `acceptedTerms` state, which is not declared until after this
        // block.
        //
        // No re-entrancy guard here, unlike the Swift twin's `inFlight`: LaunchedEffect does not re-run on
        // recomposition, only when its key changes, so this cannot fire twice for one launch. `.onAppear`
        // gives no such promise, which is why the Swift side needs the flag. Moving this call anywhere
        // that re-runs (a plain composable body, a keyless effect) would need the guard back.
        val termsCurrent =
            prefs.getString(NoopPrefs.KEY_ACCEPTED_TERMS_VERSION, "") == Terms.CURRENT_VERSION
        if (onboarded && termsCurrent) {
            com.noop.update.UpdateWatch.runIfDue(context, BuildConfig.VERSION_NAME)
        }
    }

    // Terms acknowledgment gate, over EVERYTHING (before onboarding/pairing/Bluetooth) until the
    // current terms version is accepted; re-appears if the terms materially change. (clickwrap)
    var acceptedTerms by remember {
        mutableStateOf(prefs.getString(NoopPrefs.KEY_ACCEPTED_TERMS_VERSION, "") ?: "")
    }
    if (acceptedTerms != Terms.CURRENT_VERSION) {
        TermsGateScreen(onAccept = {
            prefs.edit()
                .putString(NoopPrefs.KEY_ACCEPTED_TERMS_VERSION, Terms.CURRENT_VERSION)
                .putString(NoopPrefs.KEY_ACCEPTED_TERMS_AT, java.time.Instant.now().toString())
                .apply()
            acceptedTerms = Terms.CURRENT_VERSION
        })
        return
    }

    if (!onboarded) {
        OnboardingScreen(
            viewModel = appViewModel,
            onFinished = {
                // A brand-new user just saw the expectations in onboarding, don't also pop the
                // changelog at them; mark them current (mirrors macOS ContentView onFinished).
                prefs.edit()
                    .putBoolean(NoopPrefs.KEY_ONBOARDED, true)
                    .putString(NoopPrefs.KEY_LAST_SEEN_CHANGELOG, AppChangelog.CURRENT_VERSION)
                    .apply()
                lastSeenChangelog = AppChangelog.CURRENT_VERSION
                onboarded = true
            },
        )
        return
    }

    // Existing, onboarded user: render the native Goose shell unconditionally, and if they've
    // updated since last launch (stored version behind current), show "What's New" once over top.
    val whatsNewOpen = lastSeenChangelog != AppChangelog.CURRENT_VERSION
    com.noop.ui.goose.GooseTheme {
        com.noop.ui.goose.GooseRoot(
            viewModel = appViewModel,
            deepLinks = gooseDeepLinks,
            externalModalOpen = whatsNewOpen,
        )
    }

    if (whatsNewOpen) {
        Dialog(
            onDismissRequest = {
                prefs.edit()
                    .putString(NoopPrefs.KEY_LAST_SEEN_CHANGELOG, AppChangelog.CURRENT_VERSION)
                    .apply()
                lastSeenChangelog = AppChangelog.CURRENT_VERSION
            },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(modifier = Modifier.fillMaxSize(), color = Palette.surfaceBase) {
                WhatsNewSheet(
                    onClose = {
                        prefs.edit()
                            .putString(NoopPrefs.KEY_LAST_SEEN_CHANGELOG, AppChangelog.CURRENT_VERSION)
                            .apply()
                        lastSeenChangelog = AppChangelog.CURRENT_VERSION
                    },
                )
            }
        }
    }
}
