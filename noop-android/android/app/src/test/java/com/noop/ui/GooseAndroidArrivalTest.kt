package com.noop.ui

import com.noop.biohack.format.GooseAge
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.logicalDayNow
import com.noop.ui.presenter.GooseDockDestination
import com.noop.ui.presenter.GooseTab
import com.noop.ui.presenter.JournalSegment

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.core.app.ActivityOptionsCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import com.noop.TestBleApplication
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.data.GoldenFixtureBoot
import com.noop.sample.SampleContext
import com.noop.sample.inSample
import com.noop.ProcessWriterAdmission
import com.noop.R
import com.noop.data.DataBackup
import com.noop.data.ImportSummary
import com.noop.ingest.HealthConnectImporter
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitSystem
import com.noop.prefs.UnitPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseDock
import com.noop.ui.designsystem.components.GooseDockTab
import com.noop.ui.designsystem.components.GOOSE_HEADER_TITLE_TAG
import com.noop.ui.device.GOOSE_ARRIVAL_HOLD_TAG
import com.noop.ui.device.GOOSE_ARRIVAL_SLOW_MS
import com.noop.ui.device.GOOSE_SETUP_CONSENT_TAG
import com.noop.ui.device.GOOSE_SETUP_NOTICE_TAG
import com.noop.ui.device.GOOSE_SETUP_SKIP_TAG
import com.noop.ui.device.GOOSE_SETUP_TAG
import com.noop.ui.device.GOOSE_SETUP_TERMS_TAG
import com.noop.ui.device.GOOSE_SOURCE_TAG_PREFIX
import com.noop.ui.device.GOOSE_STORE_UNAVAILABLE_TAG
import com.noop.ui.device.GOOSE_TERMS_SHEET_TAG
import com.noop.ui.device.GooseArchiveCopy
import com.noop.ui.device.GooseArchiveStep
import com.noop.ui.device.GooseArrival
import com.noop.ui.device.GooseArrivalCopy
import com.noop.ui.device.GooseArrivalGate
import com.noop.ui.device.GooseArrivalState
import com.noop.ui.device.GooseHealthConnectRead
import com.noop.ui.device.GooseMoreActions
import com.noop.ui.device.GooseMorePage
import com.noop.ui.device.GooseProfileScreen
import com.noop.ui.device.GooseSettingsScreen
import com.noop.ui.device.MoreReads
import com.noop.ui.device.MoreSettings
import com.noop.ui.device.GooseSetupCopy
import com.noop.ui.device.GooseSourceBackend
import com.noop.ui.device.GooseSourceFlows
import com.noop.ui.device.GooseSourceId
import com.noop.ui.device.GooseSourceList
import com.noop.ui.parseGooseRouteLink
import com.noop.ui.resolveGooseLink
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseActiveFocus
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeRoute
import com.noop.ui.presenter.gooseLinkMayBeTaken
import com.noop.ui.presenter.gooseRouteMayOpen
import com.noop.ui.presenter.isBlockedInSample
import com.noop.ui.device.Terms
import com.noop.ui.device.gooseArrival
import com.noop.ui.device.gooseArrivalHolding
import com.noop.ui.device.gooseLiveSources
import com.noop.ui.device.gooseRestoreFailure
import com.noop.ui.device.gooseSources
import com.noop.ui.device.scope
import com.noop.ui.glossary.GooseGlossaryBoundaryTest
import com.noop.ui.today.GooseSampleSandbox
import java.io.File
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Inherit attachment of the localized resources and design host. The harness owns every startup action. */
class ArrivalTestApplication : TestBleApplication() {
    override fun onCreate() = Unit
}

/**
 * R2-04 Android arrival (`KS-13`, `B11`): the one-screen Setup, its synchronous versioned consent, the sample sandbox
 * from Setup and from More, and where a start of the app lands. The real gate, Setup, source rows, live source flows,
 * More, Profile, Settings, Pairing and link queue run here. [Harness.backend] records external requests.
 * [StubShell] supports legacy sandbox, link and gate tests. Installed Sample uses [launchPages].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = ArrivalTestApplication::class, qualifiers = "w360dp-h800dp-xhdpi")
class GooseAndroidArrivalTest {
    init {
        // The Compose 1.6 test rule waits for pending global writes before installing its frame clock.
        Snapshot.sendApplyNotifications()
    }

    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val sourceScopes = mutableListOf<CoroutineScope>()

    // Robolectric replaces the application, but the journal answer and process name survive.
    // Let Compose unregister launchers, detach entry sessions and close the activity first.
    private val process = object : ExternalResource() {
        private var previousName: String? = null
        private var ownsJournal = false

        override fun before() {
            previousName = GoldenFixtureBoot.processNameOverride
            GoldenFixtureBoot.processNameOverride = null
            BiohackStoreProvider.startOver()
        }

        fun provideJournal() {
            FakeCoreBiohackSeam.install()
            ownsJournal = true
        }

        override fun after() {
            sourceScopes.forEach { it.cancel() }
            GoldenFixtureBoot.processNameOverride = previousName
            HealthConnectSyncCoordinator.resetForTest()
            try {
                BiohackStoreProvider.startOver()
            } finally {
                if (ownsJournal) FakeCoreBiohackSeam.uninstall()
            }
        }
    }

    @get:Rule val arrival: RuleChain = RuleChain.outerRule(process).around(compose)

    private val app get() = RuntimeEnvironment.getApplication() as ArrivalTestApplication
    private val acceptedAt: Instant = Instant.parse("2026-12-16T01:02:03Z")

    @Before
    fun cleanStores() {
        assertFalse(app.fullStartupRan)
        assertFalse(app.isRepositoryBuilt())
        NoopPrefs.of(app).edit().clear().commit()
        profilePrefs().edit().clear().commit()
        HealthConnectSyncCoordinator.resetForTest()
    }

    // ---- Instruments: every write and every system request is counted, not assumed ---------------------------

    /** The real preferences file, with every write that goes through it counted and a switch that fails commits. */
    private class RecordingPrefs(private val real: SharedPreferences) : SharedPreferences by real {
        var commits = 0
        var applies = 0
        var failCommits = false
        val writes get() = commits + applies

        override fun edit(): SharedPreferences.Editor = RecordingEditor(real.edit())

        private inner class RecordingEditor(private val inner: SharedPreferences.Editor) : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = also { inner.putString(key, value) }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = also { inner.putStringSet(key, values) }
            override fun putInt(key: String?, value: Int) = also { inner.putInt(key, value) }
            override fun putLong(key: String?, value: Long) = also { inner.putLong(key, value) }
            override fun putFloat(key: String?, value: Float) = also { inner.putFloat(key, value) }
            override fun putBoolean(key: String?, value: Boolean) = also { inner.putBoolean(key, value) }
            override fun remove(key: String?) = also { inner.remove(key) }
            override fun clear() = also { inner.clear() }
            override fun apply() {
                applies++
                inner.apply()
            }

            /**
             * A failed commit as the platform does it: the values are already in memory when the disk write fails, and
             * only the return value says so.
             */
            override fun commit(): Boolean {
                commits++
                return inner.commit() && !failCommits
            }
        }
    }

    /** Stands in for the activity's result registry: a launch is recorded and nothing is shown. */
    private class RecordingRegistry : ActivityResultRegistry() {
        data class Launch(val requestCode: Int, val contract: ActivityResultContract<*, *>, val input: Any?)

        val launches = mutableListOf<Launch>()

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            launches += Launch(requestCode, contract, input)
        }
    }

    /** Everything one composed arrival needs, and everything it could do that a test wants to see. */
    private inner class Harness(presence: LocalDataPresence = LocalDataPresence.VerifiedEmpty) {
        val prefs = RecordingPrefs(NoopPrefs.of(app))
        val registry = RecordingRegistry()
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val admission = ProcessWriterAdmission()
        val sandbox = GooseSampleSandbox(admission)
        val bus = GooseDeepLinkBus(SavedStateHandle())
        var presence by mutableStateOf(presence)

        /** The core's store could not be opened (`CoreStoreAvailability` Unavailable), as the activity passes it. */
        var storeUnavailable by mutableStateOf(false)

        /** What the host opened, and the links it took, in order. */
        val opened = mutableListOf<String>()
        val taken = mutableListOf<GooseLinkAction>()

        var healthConnectReads = 0
        var healthConnectStatus = HealthConnectImporter.SyncStatus.COMPLETE
        var pickedIsBackup = false
        var importRows = 12
        val imported = mutableListOf<Uri>()
        val restored = mutableListOf<Pair<Uri, Boolean>>()
        var restoreResult: DataBackup.ImportResult = DataBackup.ImportResult.NeedsRestart()
        var restarts = 0
        var restoreWait: CompletableDeferred<Unit>? = null

        /** When set, telling the picked file apart waits on this, as a slow provider would make it. */
        var classifying: CompletableDeferred<Boolean>? = null

        /** Anything a source flow threw and nothing caught: on a phone, a crash. */
        val errors = mutableListOf<Throwable>()

        // Unconfined: the stand-ins never suspend unless a test makes them, so a tap's whole effect has happened when
        // the click returns.
        val backend = GooseSourceBackend(
            scope = CoroutineScope(Dispatchers.Unconfined + CoroutineExceptionHandler { _, thrown -> errors += thrown })
                .also { sourceScopes += it },
            syncHealthConnect = {
                healthConnectReads++
                HealthConnectImporter.SyncOutcome(healthConnectStatus, ImportSummary(HealthConnectImporter.SOURCE, emptyMap(), message = ""))
            },
            isBackup = { classifying?.await() ?: pickedIsBackup },
            importArchive = { uri ->
                imported += uri
                ImportSummary("WHOOP", if (importRows > 0) mapOf("dailyMetric" to importRows) else emptyMap(), message = "")
            },
            restoreBackup = { uri, allowOversize ->
                restored += uri to allowOversize
                restoreWait?.await()
                restoreResult
            },
            restart = { restarts++ },
            sampleActive = { inSample() || sandbox.isActive },
        )
        lateinit var state: GooseArrivalState

        val record get() = NoopPrefs.consentRecord(NoopPrefs.of(app))
        val sampleOn get() = sandbox.isActive
    }

    /**
     * More's doors as the shell wires them: each asks for its route, and the route opens only by the shell's own rule
     * ([gooseRouteMayOpen]). Record only pushes the production router accepted.
     */
    private fun moreActions(h: Harness, entry: GooseShellEntry, router: GooseRouter): GooseMoreActions {
        fun door(route: GooseRoute, name: String): () -> Unit = {
            if (router.push(route, entry.sampleActive)) {
                h.opened += name
            }
        }
        return GooseMoreActions(
            onOpenDataSources = door(GooseRoute.DataSources, "dataSources"), onOpenDevices = door(GooseRoute.Devices, "devices"),
            onOpenStrapHub = door(GooseRoute.StrapHub, "strap"), onOpenSleepPlanner = door(GooseRoute.SleepPlanner, "planner"),
            onOpenWristAlerts = door(GooseRoute.WristAlerts, "wristAlerts"), onOpenLocalBackup = door(GooseRoute.LocalBackupExport, "backup"),
            onOpenProfile = door(GooseRoute.Profile, "profile"), onOpenHealthMonitor = door(GooseRoute.Health, "healthMonitor"),
            onOpenBehaviours = door(GooseRoute.Journal, "behaviours"),
            onOpenBloodworkVault = door(GooseRoute.BloodworkVault(), "bloodwork"),
            onOpenLab = door(GooseRoute.BiohackLab, "lab"),
            onOpenHealthspan = door(GooseRoute.Healthspan, "healthspan"),
            onOpenSettings = door(GooseRoute.Settings, "settings"), onOpenAbout = door(GooseRoute.About, "about"),
            onOpenDiagnostics = door(GooseRoute.Diagnostics, "diagnostics"), onOpenEcg = door(GooseRoute.Ecg, "ecg"),
            onTrySampleData = entry.onEnterSample, onExitSampleData = entry.onExitSample,
        )
    }

    /**
     * The shell's stand-in. It takes links by the shell's own rule ([gooseLinkMayBeTaken]), opens where it is told to
     * ([GooseShellEntry.start]), changes tab on every tap (no door closes in the sandbox) and, on More, draws the real
     * live source rows, and in the old in-process sandbox the way out. Installed Sample uses [launchPages].
     */
    @Composable
    private fun StubShell(h: Harness, entry: GooseShellEntry) {
        var tab by rememberSaveable { mutableStateOf(if (entry.start == GooseShellStart.More) GooseTab.More else GooseTab.Today) }
        val pending by h.bus.pending.collectAsState()
        LaunchedEffect(pending, entry.holdLinks) {
            val token = pending.firstOrNull() ?: return@LaunchedEffect
            if (!gooseLinkMayBeTaken(entry.holdLinks, shellFree = true, alreadyAnswered = false)) return@LaunchedEffect
            h.bus.consume(token)?.let { h.taken += it }
        }
        LaunchedEffect(Unit) { if (entry.start == GooseShellStart.Pairing) h.opened += "pairing" }
        fun select(next: GooseTab) {
            tab = next
        }
        Column(Modifier.fillMaxSize()) {
            Text(if (entry.sampleActive) SHELL_SAMPLE else SHELL_LIVE)
            Text(STUB_PAGE + tab.name)
            Text("Open More", Modifier.testTag(TO_MORE_TAG).clickable { select(GooseTab.More) })
            Text("Open Journal", Modifier.testTag(TO_JOURNAL_TAG).clickable { select(GooseTab.Journal) })
            Text("Open Trends", Modifier.testTag(TO_TRENDS_TAG).clickable { select(GooseTab.Trends) })
            if (tab == GooseTab.More) {
                GooseSourceList(
                    if (entry.sampleActive) gooseSources(null, null, null, null, onExitSampleData = entry.onExitSample)
                    else gooseLiveSources(h.backend, onOpenStrap = { h.opened += "devices" }, onTrySampleData = entry.onEnterSample),
                )
            }
        }
    }

    @Composable
    private fun Gate(h: Harness, recordLaunches: Boolean, shell: @Composable (GooseShellEntry) -> Unit = { StubShell(h, it) }) {
        val gate = @Composable {
            val mode by h.admission.sessionMode.collectAsState()
            GooseArrivalGate(
                state = h.state, presence = h.presence,
                sampleActive = mode == ProcessWriterAdmission.SessionMode.EPHEMERAL_SAMPLE, backend = h.backend,
                storeUnavailable = h.storeUnavailable,
                onEnterSample = { h.backend.scope.launch { h.sandbox.enter(LocalDate.of(2026, 12, 16)) } },
                onExitSample = { h.backend.scope.launch { h.sandbox.exit() } },
            ) { entry -> shell(entry) }
        }
        if (recordLaunches) CompositionLocalProvider(LocalActivityResultRegistryOwner provides h.registryOwner) { gate() } else gate()
    }

    /** Composes the real arrival gate over [h]. With [recordLaunches] off, system requests go to the real activity. */
    private fun launch(h: Harness, recordLaunches: Boolean = true) {
        h.state = GooseArrivalState(h.prefs, now = { acceptedAt })
        compose.setContent { Gate(h, recordLaunches) }
        compose.waitForIdle()
    }

    /** The same gate under a tester that can recreate it from saved state, as a recreated activity would. */
    private fun launchRestorable(h: Harness): StateRestorationTester {
        h.state = GooseArrivalState(h.prefs, now = { acceptedAt })
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Gate(h, recordLaunches = true) }
        compose.waitForIdle()
        return restoration
    }

    private lateinit var liveRouter: GooseRouter
    private lateinit var displayedRouter: GooseRouter

    /**
     * MainActivity stays on its tab while SampleActivity runs over it. Model the two
     * activity lifetimes independently without starting a process or filling native stores.
     * Both gates pass sampleActive=false. The sample's process name and context isolate it.
     */
    private fun launchPages(h: Harness): SampleContext {
        val activity = compose.activity
        val sample = SampleContext.of(activity)
        liveRouter = GooseRouter()
        h.state = GooseArrivalState(h.prefs, now = { acceptedAt })
        var visiting by mutableStateOf(false)
        fun visit(on: Boolean) {
            GoldenFixtureBoot.processNameOverride = if (on) app.packageName + SampleContext.PROCESS_SUFFIX else null
            visiting = on
        }
        // Activity-scoped, with no application startup or BLE reconnect. Settings and
        // Profile read the current page context for the fields exercised below.
        val vm = ViewModelProvider(activity)[AppViewModel::class.java]
        compose.setContent {
            key(visiting) {
                val context = if (visiting) sample else activity
                val state = if (visiting) remember { GooseArrivalState(NoopPrefs.of(sample)) } else h.state
                CompositionLocalProvider(
                    LocalContext provides context,
                    LocalActivityResultRegistryOwner provides h.registryOwner,
                ) {
                    GooseArrivalGate(
                        state = state, presence = if (visiting) LocalDataPresence.Loading else h.presence,
                        sampleActive = false, backend = h.backend,
                        onEnterSample = { visit(true) }, onExitSample = { visit(false) },
                    ) { entry ->
                        assertEquals(GooseShellStart.Today, entry.start)
                        val router = if (visiting) remember { GooseRouter() } else liveRouter
                        SideEffect { displayedRouter = router }
                        ArrivalPages(h, entry, router, vm)
                    }
                }
            }
        }
        compose.waitForIdle()
        return sample
    }

    /** Exercise the production dock, router and editors over synthetic More reads. */
    @Composable
    private fun ArrivalPages(h: Harness, entry: GooseShellEntry, router: GooseRouter, vm: AppViewModel) {
        val actions = moreActions(h, entry, router)
        val back: () -> Unit = { router.pop() }
        when (val page = router.topRoute) {
            GooseRoute.Profile -> GooseProfileScreen(vm, back, actions.onOpenSettings)
            GooseRoute.Settings -> GooseSettingsScreen(
                vm, back, actions.onOpenDataSources, actions.onOpenLocalBackup, actions.onOpenWristAlerts,
                checkNotNull(actions.onOpenDiagnostics),
            )
            null -> Box(Modifier.fillMaxSize()) {
                if (router.door == GooseDoor.More) {
                    GooseMorePage(
                        strap = if (inSample()) GooseStrapState.NotConnected else GooseStrapState.NonePaired,
                        synced = null, reads = MoreReads(), settings = MoreSettings(),
                        version = "0.3.0", today = LocalDate.of(2026, 12, 16), isSample = inSample(), actions = actions,
                        openStrap = actions.onOpenStrapHub, listState = router.moreListState,
                    )
                }
                GooseDock(
                    selected = GooseDockTab.valueOf(router.door.name),
                    select = { router.selectDoor(GooseDoor.valueOf(it.name)) },
                    add = GooseAction("Add", enabled = false) {},
                    modifier = Modifier.align(Alignment.BottomCenter).testTag("arrival.dock"),
                )
            }
            else -> error("Unexpected route: $page")
        }
    }

    private fun dock(label: String) = compose.onNode(hasText(label) and hasClickAction())

    private fun row(title: String) = compose.onNodeWithText(title).also {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(title))
        it.assertIsDisplayed()
    }

    private fun sampleSwitch() = compose.onNodeWithText("Sample data").also {
        // More scrolls underneath its dock. Scroll the next section into view so a
        // real touch on the switch cannot select a tab through the overlapping bounds.
        row("Diagnostics")
        it.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        val dockTop = compose.onNodeWithTag("arrival.dock").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Sample data above dock", it.fetchSemanticsNode().boundsInRoot.bottom <= dockTop)
    }

    private fun openMore(sample: Boolean = false) {
        dock("Today").assertIsSelected()
        assertEquals(sample, inSample())
        assertEquals("Sample owns a separate router", sample, displayedRouter !== liveRouter)
        assertEquals(GooseDoor.Today, displayedRouter.door)
        dock("More").performClick()
        dock("More").assertIsSelected()
        assertEquals(GooseDoor.More, displayedRouter.door)
        compose.onNodeWithTag("screen.more").assertIsDisplayed()
    }

    private fun exitToLiveMore() {
        assertEquals(GooseDoor.More, liveRouter.door)
        sampleSwitch().assertIsOn().performClick()
        dock("More").assertIsSelected()
        assertSame(liveRouter, displayedRouter)
        assertFalse(inSample())
        row("Sample data").assertIsOff()
        row("Data sources").assertIsEnabled().assertHasClickAction()
    }

    private fun source(id: GooseSourceId) = compose.onNodeWithTag(GOOSE_SOURCE_TAG_PREFIX + id.name)
    private fun consent() = compose.onNodeWithTag(GOOSE_SETUP_CONSENT_TAG)
    private fun skip() = compose.onNodeWithTag(GOOSE_SETUP_SKIP_TAG)

    /** Leaves the sample where the mark in the header leads: its row on More. */
    private fun leaveSample() {
        compose.onNodeWithTag(TO_MORE_TAG).performClick()
        compose.waitForIdle()
        source(GooseSourceId.SampleData).performClick()
    }
    private fun assertOnSetup() = compose.onNodeWithTag(GOOSE_SETUP_TAG).assertIsDisplayed()
    private fun assertNoSetup() = compose.onAllNodesWithTag(GOOSE_SETUP_TAG).assertCountEquals(0)
    private fun assertShell(label: String) = compose.onNodeWithText(label).assertIsDisplayed()
    private fun profilePrefs(): SharedPreferences = app.getSharedPreferences(PROFILE_PREFS, Context.MODE_PRIVATE)

    /**
     * Every preference file the app holds, as the process sees it now. A write made with `apply()` is here at once,
     * before it reaches the file, so this catches what a comparison of the files could miss.
     */
    private fun preferencesInMemory(): Map<String, Map<String, Any?>> {
        val onDisk = File(app.dataDir, "shared_prefs").listFiles().orEmpty().map { it.name.removeSuffix(".xml") }
        return (onDisk + PROFILE_PREFS + NoopPrefs.NAME).toSortedSet().associateWith { name ->
            app.getSharedPreferences(name, Context.MODE_PRIVATE).all.toSortedMap()
        }
    }

    private fun semanticsClick(text: String): () -> Boolean =
        compose.onNodeWithText(text).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!

    private fun assertNoShell() {
        compose.onAllNodesWithText(SHELL_LIVE).assertCountEquals(0)
        compose.onAllNodesWithText(SHELL_SAMPLE).assertCountEquals(0)
    }

    private fun heightDp(tag: String): Float {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        return node.size.height / node.layoutInfo.density.density
    }

    /** Every file under the app's data directory, by content: preferences, databases and everything else it holds. */
    private fun storesOnDisk(): Map<String, String> {
        val root = app.dataDir
        return root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to "${it.length()}:${it.readBytes().contentHashCode()}" }
    }

    /** A real SQLite store beside the preferences, so "no SQLite write" is measured against a database that exists. */
    private fun seedDatabase(): File {
        app.openOrCreateDatabase(PROBE_DB, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS probe(v INTEGER)")
            db.execSQL("INSERT INTO probe VALUES (1)")
        }
        return app.getDatabasePath(PROBE_DB)
    }

    /** What the system was asked for through the real activity since the last call: a permission request, or an activity started. */
    private fun systemRequests(): List<String> = buildList {
        val activity = shadowOf(compose.activity)
        activity.lastRequestedPermission?.let { add("permissions ${it.requestedPermissions.toList()}") }
        generateSequence { activity.nextStartedActivity }.forEach { add("activity ${it.action}") }
    }

    // ---- 1. Cold launch ---------------------------------------------------------------------------------------

    @Test
    fun coldLaunchShowsSetupWithFourSourcesConsentAndSkipAndAsksTheSystemForNothing() {
        val h = Harness()
        launch(h)
        assertOnSetup()
        assertNoShell()
        compose.onNodeWithText(GooseSetupCopy.HEADLINE).assertIsDisplayed()
        compose.onNodeWithText(GooseSetupCopy.SUBTITLE).assertIsDisplayed()

        // Four source rows, in the shared order, each a 66 dp target with its title and one line of scope.
        val rows = GooseSourceId.entries.map { id -> source(id).assertIsDisplayed().assertHasClickAction().fetchSemanticsNode() }
        assertEquals("rows run top to bottom in the shared order", rows.map { it.positionInRoot.y }.sorted(), rows.map { it.positionInRoot.y })
        for (id in GooseSourceId.entries) assertTrue("$id row is ${heightDp(GOOSE_SOURCE_TAG_PREFIX + id.name)} dp", heightDp(GOOSE_SOURCE_TAG_PREFIX + id.name) >= 66f)
        for (title in listOf("Health Connect", "WHOOP Strap", "Import archive", "Try Sample Data")) compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText("Sleep, HRV and heart rate · 30 days").assertIsDisplayed()
        compose.onNodeWithText("Bluetooth · scans only after you tap").assertIsDisplayed()
        compose.onNodeWithText("WHOOP or Goose backup").assertIsDisplayed()

        // The versioned clickwrap is unchecked, Skip and the terms link are there, and each is a 48 dp target.
        consent().assertIsDisplayed().assertIsOff()
        compose.onNodeWithText(GooseSetupCopy.CONSENT).assertIsDisplayed()
        // The row names the version it records.
        compose.onNodeWithText(GooseSetupCopy.version(Terms.CURRENT_VERSION)).assertIsDisplayed()
        assertTrue(GooseSetupCopy.version(Terms.CURRENT_VERSION).endsWith(Terms.CURRENT_VERSION))
        skip().assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithTag(GOOSE_SETUP_TERMS_TAG).assertIsDisplayed().assertHasClickAction()
        for (tag in listOf(GOOSE_SETUP_CONSENT_TAG, GOOSE_SETUP_SKIP_TAG, GOOSE_SETUP_TERMS_TAG)) {
            assertTrue("$tag is ${heightDp(tag)} dp", heightDp(tag) >= 48f)
        }

        // No pitch, no hint, no babying: Setup carries exactly its own lines and the four rows' lines.
        // GooseHeader tries three title sizes. Only the placed candidate is drawn
        // and exposed to accessibility. A second placed title must still fail.
        val placed = SemanticsMatcher("placed") { it.layoutInfo.isPlaced }
        val wordmark = hasText(GooseSetupCopy.WORDMARK) or hasContentDescription(GooseSetupCopy.WORDMARK)
        compose.onNode(placed and wordmark).assertIsDisplayed()
        val shown = textsOnScreen()
        val expected = listOf(
            GooseSetupCopy.WORDMARK, GooseSetupCopy.SKIP, GooseSetupCopy.HEADLINE, GooseSetupCopy.SUBTITLE,
            GooseSetupCopy.CONSENT, GooseSetupCopy.version(Terms.CURRENT_VERSION), GooseSetupCopy.TERMS_LINK, GooseSetupCopy.DISCLAIMER,
        ) + gooseSources({}, {}, {}, {}).flatMap { listOf(it.title, it.scope) }
        assertEquals(expected.sorted(), shown.sorted())
        for (babying in listOf("Tip", "Swipe", "Welcome", "Get started", "Next", "Let's")) {
            assertTrue("\"$babying\" on Setup", shown.none { it.contains(babying, ignoreCase = true) })
        }

        // Composing Setup wrote nothing and asked the system for nothing.
        assertEquals("launches", emptyList<RecordingRegistry.Launch>(), h.registry.launches)
        assertEquals(0, h.prefs.writes)
        assertEquals(0, h.healthConnectReads)
        assertNull(h.record)
    }

    /** The same cold launch against the real activity: no permission dialog and no activity for a result, before a tap. */
    @Test
    fun coldLaunchAndUncheckedTapsReachTheRealActivityWithNothing() {
        val h = Harness()
        launch(h, recordLaunches = false)
        assertOnSetup()
        assertEquals(emptyList<String>(), systemRequests())
        for (id in listOf(GooseSourceId.HealthConnect, GooseSourceId.WhoopStrap, GooseSourceId.ImportArchive)) source(id).performClick()
        skip().performClick()
        compose.waitForIdle()
        assertEquals("unchecked taps ask the system for nothing", emptyList<String>(), systemRequests())
        // Positive control: once consent is given, the archive row's picker does reach the activity, and this sees it.
        consent().performClick()
        source(GooseSourceId.ImportArchive).performClick()
        compose.waitForIdle()
        assertEquals(listOf("activity ${Intent.ACTION_OPEN_DOCUMENT}"), systemRequests())
    }

    // ---- 2. Live actions need the consent checkbox -------------------------------------------------------------

    @Test
    fun liveRowsAndSkipWithoutConsentStayOnSetupWriteNothingAndOpenNoDialog() {
        seedDatabase()
        val h = Harness()
        h.bus.accept(Intent(Intent.ACTION_VIEW, Uri.parse("goose://open/food")))
        launch(h)
        val before = storesOnDisk()
        val taps: List<Pair<String, () -> Unit>> = listOf(
            "Skip" to { skip().performClick() },
            "Health Connect" to { source(GooseSourceId.HealthConnect).performClick() },
            "WHOOP Strap" to { source(GooseSourceId.WhoopStrap).performClick() },
            "Import archive" to { source(GooseSourceId.ImportArchive).performClick() },
        )
        for ((name, tap) in taps) {
            tap()
            compose.waitForIdle()
            assertOnSetup()
            assertNoShell()
            // Consent is asked for in place, and still is not given.
            compose.onNodeWithTag(GOOSE_SETUP_NOTICE_TAG).assertIsDisplayed()
            compose.onNodeWithText(GooseSetupCopy.CONSENT_NEEDED).assertIsDisplayed()
            consent().assertIsOff()
            assertEquals("$name: preference writes", 0, h.prefs.writes)
            assertEquals("$name: stores on disk", before, storesOnDisk())
            assertEquals("$name: system requests", emptyList<RecordingRegistry.Launch>(), h.registry.launches)
            assertEquals("$name: Health Connect reads", 0, h.healthConnectReads)
            assertEquals("$name: pages opened", emptyList<String>(), h.opened)
            assertFalse("$name: consent in memory", h.state.consentAccepted)
            assertFalse("$name: Setup finished", h.state.onboarded)
            assertNull("$name: consent on record", h.record)
            assertEquals("$name: the waiting link stays queued", 1, h.bus.pending.value.size)
        }
        // Checking the box clears the prompt and, alone, still writes nothing: consent is recorded by an action.
        consent().performClick()
        compose.waitForIdle()
        consent().assertIsOn()
        compose.onAllNodesWithTag(GOOSE_SETUP_NOTICE_TAG).assertCountEquals(0)
        assertEquals(0, h.prefs.writes)
        assertNull(h.record)
    }

    /** Negative control: with the box checked, the very same taps do write and do reach the system, and are counted. */
    @Test
    fun negativeControl_withConsentTheSameTapsWriteAndAskAndAreCounted() {
        declareHealthConnectPermissions()
        val h = Harness()
        launch(h)
        val before = storesOnDisk()
        consent().performClick()
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        assertEquals("one commit: the consent", 1, h.prefs.commits)
        assertNotEquals("the preferences file changed", before, storesOnDisk())
        assertEquals("one system request: the Health Connect dialog", 1, h.registry.launches.size)
        assertNotNull(h.record)
    }

    // ---- 3. Synchronous commit ---------------------------------------------------------------------------------

    @Test
    fun aFailedCommitRefusesToAdvanceAndKeepsConsentUnaccepted() {
        declareHealthConnectPermissions()
        val h = Harness()
        h.prefs.failCommits = true
        launch(h)
        consent().performClick()
        val failing: List<Pair<String, () -> Unit>> = listOf(
            "Skip" to { skip().performClick() },
            "Health Connect" to { source(GooseSourceId.HealthConnect).performClick() },
            "WHOOP Strap" to { source(GooseSourceId.WhoopStrap).performClick() },
            "Import archive" to { source(GooseSourceId.ImportArchive).performClick() },
        )
        for ((name, tap) in failing) {
            val commitsBefore = h.prefs.commits
            tap()
            compose.waitForIdle()
            assertOnSetup()
            assertNoShell()
            compose.onNodeWithText(GooseSetupCopy.NOT_SAVED).assertIsDisplayed()
            assertTrue("$name: the write was attempted with commit()", h.prefs.commits > commitsBefore)
            assertFalse("$name: consent in memory", h.state.consentAccepted)
            assertFalse("$name: Setup finished", h.state.onboarded)
            assertNull("$name: no consent is left on record", h.record)
            assertFalse(NoopPrefs.consentAccepted(NoopPrefs.of(app), Terms.CURRENT_VERSION))
            assertFalse(NoopPrefs.onboardingCompleted(NoopPrefs.of(app)))
            assertEquals("$name: system requests", emptyList<RecordingRegistry.Launch>(), h.registry.launches)
            assertEquals("$name: Health Connect reads", 0, h.healthConnectReads)
            assertEquals("$name: pages opened", emptyList<String>(), h.opened)
        }
        assertEquals("consent is never written with apply()", 0, h.prefs.applies)

        // Positive control: the same tap with a commit that reaches disk records the versioned consent and advances.
        h.prefs.failCommits = false
        skip().performClick()
        compose.waitForIdle()
        assertNoSetup()
        assertShell(SHELL_LIVE)
        assertEquals(NoopPrefs.ConsentRecord(Terms.CURRENT_VERSION, acceptedAt.toString()), h.record)
        assertTrue(h.state.consentAccepted && h.state.onboarded)
        val real = NoopPrefs.of(app)
        assertTrue(NoopPrefs.onboardingCompleted(real))
        assertEquals("a new arrival is not shown the release notes", AppChangelog.CURRENT_VERSION, real.getString(NoopPrefs.KEY_LAST_SEEN_CHANGELOG, null))
        assertEquals(0, h.prefs.applies)
        // A second process reads the same record.
        val reread = GooseArrivalState(NoopPrefs.of(app))
        assertTrue(reread.consentAccepted && reread.onboarded)
    }

    @Test
    fun theConsentHelpersCommitSynchronouslyAndAFailedCommitPutsTheEarlierRecordBack() {
        val prefs = RecordingPrefs(NoopPrefs.of(app))
        // An earlier version is on record: a material change asks again.
        assertTrue(NoopPrefs.commitConsent(prefs, "1.0", Instant.parse("2026-01-01T00:00:00Z")))
        assertEquals(1, prefs.commits)
        assertFalse(NoopPrefs.consentAccepted(prefs, Terms.CURRENT_VERSION))
        assertTrue(NoopPrefs.consentAccepted(prefs, "1.0"))

        prefs.failCommits = true
        assertFalse(NoopPrefs.commitConsent(prefs, Terms.CURRENT_VERSION, acceptedAt))
        assertEquals("the earlier record is back", NoopPrefs.ConsentRecord("1.0", "2026-01-01T00:00:00Z"), NoopPrefs.consentRecord(prefs))
        assertFalse(NoopPrefs.commitOnboardingCompleted(prefs, AppChangelog.CURRENT_VERSION))
        assertFalse(NoopPrefs.onboardingCompleted(prefs))
        assertFalse(prefs.contains(NoopPrefs.KEY_ONBOARDED))
        assertNull(prefs.getString(NoopPrefs.KEY_LAST_SEEN_CHANGELOG, null))

        prefs.failCommits = false
        assertTrue(NoopPrefs.commitConsent(prefs, Terms.CURRENT_VERSION, acceptedAt))
        assertEquals(NoopPrefs.ConsentRecord(Terms.CURRENT_VERSION, acceptedAt.toString()), NoopPrefs.consentRecord(prefs))
        assertTrue(NoopPrefs.commitOnboardingCompleted(prefs, AppChangelog.CURRENT_VERSION))
        assertTrue(NoopPrefs.onboardingCompleted(prefs))
        assertEquals(0, prefs.applies)

        // Negative control: without the restore, a failed commit leaves the new version readable in this process.
        NoopPrefs.of(app).edit().clear().commit()
        prefs.failCommits = true
        assertFalse(prefs.edit().putString(NoopPrefs.KEY_ACCEPTED_TERMS_VERSION, Terms.CURRENT_VERSION).commit())
        assertTrue("a bare failed commit is still read back as accepted", NoopPrefs.consentAccepted(prefs, Terms.CURRENT_VERSION))
    }

    // ---- 4. Sample sandbox from Setup and from More ------------------------------------------------------------

    @Test
    fun sampleFromSetupWritesNothingHidesLiveActionsAndExitsBackToUncheckedSetup() {
        seedDatabase()
        val h = Harness()
        launch(h)
        val before = storesOnDisk()
        val generation = h.admission.currentGeneration()
        consent().assertIsOff()

        source(GooseSourceId.SampleData).performClick()
        compose.waitForIdle()
        assertTrue("the process-wide sandbox is on", h.sampleOn && h.admission.isSampleMode)
        assertTrue(h.admission.currentGeneration() > generation)
        assertNoSetup()
        assertShell(SHELL_SAMPLE)
        assertShell(ON_TODAY)

        // More inside the sandbox: the live source rows are gone and the only source row is the way out.
        compose.onNodeWithTag(TO_MORE_TAG).performClick()
        compose.waitForIdle()
        for (id in listOf(GooseSourceId.HealthConnect, GooseSourceId.WhoopStrap, GooseSourceId.ImportArchive)) source(id).assertDoesNotExist()
        source(GooseSourceId.SampleData).assertIsDisplayed()
        compose.onNodeWithText("Exit Sample Data").assertIsDisplayed()
        compose.onAllNodesWithText("Try Sample Data").assertCountEquals(0)

        // Nothing was written, nothing was asked, and consent is still not given.
        assertEquals("preference writes", 0, h.prefs.writes)
        assertEquals("preferences and SQLite on disk", before, storesOnDisk())
        assertEquals(emptyList<RecordingRegistry.Launch>(), h.registry.launches)
        assertFalse(h.state.consentAccepted || h.state.onboarded)
        assertNull(h.record)

        // One tap leaves, back to Setup with the box still unchecked.
        leaveSample()
        compose.waitForIdle()
        assertFalse(h.sampleOn || h.admission.isSampleMode)
        assertOnSetup()
        assertNoShell()
        consent().assertIsOff()
        assertEquals(0, h.prefs.writes)
        assertEquals(before, storesOnDisk())
        assertNull(h.record)
        assertFalse(NoopPrefs.onboardingCompleted(NoopPrefs.of(app)))
    }

    @Test
    fun aStoreThatCannotOpenReplacesTheShellAndTheShellComesBackWithNoTapWhenItOpens() {
        assertTrue(NoopPrefs.commitConsent(NoopPrefs.of(app), Terms.CURRENT_VERSION, acceptedAt))
        assertTrue(NoopPrefs.commitOnboardingCompleted(NoopPrefs.of(app), AppChangelog.CURRENT_VERSION))
        val h = Harness(presence = LocalDataPresence.Loading)
        launch(h)
        // While the store opens (or is slow), someone past Setup is in the shell, as before.
        assertShell(SHELL_LIVE)

        h.storeUnavailable = true
        compose.waitForIdle()
        // Before the change an onboarded person stayed in an empty shell that accepted taps it could not save.
        compose.onNodeWithTag(GOOSE_STORE_UNAVAILABLE_TAG).assertIsDisplayed()
        assertNoShell()
        assertNoSetup()
        assertEquals(
            listOf(GooseArrivalCopy.UNAVAILABLE_TITLE, GooseArrivalCopy.UNAVAILABLE_BODY, GooseArrivalCopy.RESTART).sorted(),
            textsOnScreen().sorted(),
        )
        compose.onNodeWithText(GooseArrivalCopy.RESTART).performClick()
        assertEquals("Restart Goose restarts", 1, h.restarts)

        // A later open succeeds: the shell is back, with no tap.
        h.storeUnavailable = false
        compose.waitForIdle()
        compose.onAllNodesWithTag(GOOSE_STORE_UNAVAILABLE_TAG).assertCountEquals(0)
        assertShell(SHELL_LIVE)
        assertShell(ON_TODAY)
    }

    @Test
    fun sampleFromMoreWritesNothingHidesLiveActionsAndExitReturnsToLiveMore() {
        seedDatabase()
        assertTrue(NoopPrefs.commitConsent(NoopPrefs.of(app), Terms.CURRENT_VERSION, acceptedAt))
        assertTrue(NoopPrefs.commitOnboardingCompleted(NoopPrefs.of(app), AppChangelog.CURRENT_VERSION))
        val h = Harness(presence = LocalDataPresence.Loading)
        launchPages(h)
        assertNoSetup()
        openMore()
        val before = storesOnDisk()

        repeat(2) {
            assertLiveSources()
            sampleSwitch().assertIsOff().performClick()
            openMore(sample = true)
            assertFalse(h.sampleOn || h.admission.isSampleMode)
            assertSampleRestrictions(h)
            assertEquals(before, storesOnDisk())
            exitToLiveMore()
            assertEquals(before, storesOnDisk())
        }
        assertLiveSources()
        assertTrue(h.opened.isEmpty())
        assertEquals(0, h.prefs.writes)
        assertEquals(emptyList<RecordingRegistry.Launch>(), h.registry.launches)
    }

    private fun assertLiveSources() {
        for (title in listOf("Strap", "Wrist alerts", "ECG recordings", "Backup", "Data sources", "Diagnostics")) {
            row(title).assertIsEnabled().assertHasClickAction()
        }
        row("Sample data").assertIsOff()
        dock("More").assertIsSelected()
    }

    private fun assertSampleRestrictions(h: Harness) {
        for (title in listOf("Wrist alerts", "ECG recordings", "Backup", "Data sources", "Diagnostics")) {
            row(title).assertIsNotEnabled()
        }
        for (id in listOf(GooseSourceId.HealthConnect, GooseSourceId.WhoopStrap, GooseSourceId.ImportArchive)) {
            source(id).assertDoesNotExist()
        }
        assertEquals(0, h.healthConnectReads)
        assertTrue(h.imported.isEmpty() && h.restored.isEmpty())
        assertTrue(h.registry.launches.isEmpty())
        assertTrue(systemRequests().isEmpty())
    }

    /** One of every page the shell can push. The set is checked against the routes that exist, so none is left out. */
    private val everyRoute: List<GooseRoute> = listOf(
        GooseRoute.RecoveryDetail(),
        GooseRoute.MetricHistory(com.noop.ui.trends.GooseMetricKey.Hrv),
        GooseRoute.SleepNight(0L),
        GooseRoute.DayTimeline(0L),
        GooseRoute.Workout("device", "device", "run", 0L, 1L),
        GooseRoute.JournalEvidence("caffeine", "hrv"),
        GooseRoute.BloodworkVault(),
        GooseRoute.Timeline36h(0L),
        GooseRoute.RrOscilloscope(0L),
        GooseRoute.StrainDetail(), GooseRoute.Ecg, GooseRoute.Health,
        GooseRoute.LocalBackupExport, GooseRoute.Journal, GooseRoute.LiveHrStress, GooseRoute.StrapHub, GooseRoute.SleepHistory(0L),
        GooseRoute.SleepPlanner, GooseRoute.Settings, GooseRoute.Stress, GooseRoute.Breathe, GooseRoute.LiveWorkout,
        GooseRoute.BiohackLab, GooseRoute.BodyLoadPk(), GooseRoute.StackDetail("s"), GooseRoute.DoseDetail("d", 0L),
        GooseRoute.PreviousDoses("d"), GooseRoute.PreviousSessions(GooseRoute.Workout(deviceId = "device", source = "device", sport = "run", startTs = 0L, endTs = 1L)),
        GooseRoute.FoodEnergy(), GooseRoute.DeltasDetail, GooseRoute.Devices,
        GooseRoute.DataSources, GooseRoute.Diagnostics, GooseRoute.Healthspan, GooseRoute.WristAlerts,
        GooseRoute.Profile, GooseRoute.About,
    )

    @Test
    fun insideTheSandboxAllFourDoorsAndSampleViewsOpenWhileLiveHardwareAndPrefsStayBlocked() {
        assertEquals(
            "every route is in the list above",
            GooseRoute::class.java.declaredClasses.map { it.simpleName }.toSet(),
            everyRoute.map { it::class.java.simpleName }.toSet(),
        )
        val blockedNames = setOf(
            "LocalBackupExport", "Devices", "DataSources", "StrapHub", "Diagnostics",
            "WristAlerts", "SleepPlanner", "Settings", "Profile",
            "LiveWorkout", "Ecg", "BloodworkVault", "BiohackLab", "Healthspan", "LiveHrStress",
        )
        for (route in everyRoute) {
            val shouldBlock = route::class.java.simpleName in blockedNames
            assertEquals("$route blocked in sandbox", shouldBlock, route.isBlockedInSample())
            assertEquals("$route in the sandbox", !shouldBlock, gooseRouteMayOpen(sampleActive = true, route = route))
            assertTrue("$route on live data", gooseRouteMayOpen(sampleActive = false, route = route))
        }
        assertTrue(GooseRoute.Profile.isBlockedInSample() && GooseRoute.Settings.isBlockedInSample())

        // The legacy in-process sandbox has no private settings context. It must
        // still refuse these doors even when invoked directly instead of via a row.
        val h = Harness()
        val router = GooseRouter()
        val doors = moreActions(h, GooseShellEntry(sampleActive = true), router)
        for (door in listOf(
            doors.onOpenProfile, doors.onOpenSettings, doors.onOpenDataSources, doors.onOpenDevices,
            doors.onOpenStrapHub, doors.onOpenSleepPlanner, doors.onOpenWristAlerts, doors.onOpenLocalBackup,
        )) door()
        assertTrue(router.stack.isEmpty())
        assertTrue(h.opened.isEmpty())
    }

    // ---- 4b. The sandbox and the pages that save settings (R2b finding 1) ----------------------------------------

    private fun editProfileAndSettings(context: Context) {
        row("Profile").assertIsEnabled().performClick()
        compose.onNodeWithText("Sex").assertIsDisplayed()
        val profile = context.getSharedPreferences(PROFILE_PREFS, Context.MODE_PRIVATE)
        assertTrue("opening Profile is a read", profile.all.isEmpty())
        compose.onNodeWithText("Sex").performClick()
        compose.onNodeWithText("Female").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(mapOf("sex" to "female"), profile.all)
        compose.onNodeWithTag("header.back").performClick()
        dock("More").assertIsSelected()

        row("Settings").assertIsEnabled().performClick()
        compose.onNodeWithText("Measurements").assertIsDisplayed().performClick()
        compose.onNodeWithText("Metric").assertIsDisplayed().performClick()
        compose.onNodeWithText("Celsius").assertIsDisplayed()
        row("High contrast").assertIsOff().performClick()
        row("High contrast").assertIsOn()
        assertEquals(UnitSystem.METRIC, UnitPrefs.system(context))
        assertEquals(TemperatureUnit.CELSIUS, UnitPrefs.temperature(context))
        assertTrue(NoopPrefs.highContrast(context))
        if (inSample()) {
            for (title in listOf("Wrist alerts", "Stay connected in the background", "Data sources", "Save to Health Connect")) {
                row(title).assertIsNotEnabled()
            }
        }
        compose.onNodeWithTag("header.back").performClick()
        dock("More").assertIsSelected()
    }

    private fun theSandboxLeavesProfileAndSettingsAlone(fromMore: Boolean) {
        val liveDb = seedDatabase()
        if (fromMore) {
            assertTrue(NoopPrefs.commitConsent(NoopPrefs.of(app), Terms.CURRENT_VERSION, acceptedAt))
            assertTrue(NoopPrefs.commitOnboardingCompleted(NoopPrefs.of(app), AppChangelog.CURRENT_VERSION))
        }
        val h = Harness()
        val sample = launchPages(h)
        // Explicit units remove locale dependence. Selecting Metric must change only the active file.
        for (context in listOf(app, sample)) {
            assertTrue(NoopPrefs.of(context).edit().putString(NoopPrefs.KEY_UNIT_SYSTEM, UnitSystem.IMPERIAL.raw).commit())
        }
        if (fromMore) openMore() else assertOnSetup()
        val samplePrefs = setOf("sample.$PROFILE_PREFS", "sample.${NoopPrefs.NAME}")
        fun livePreferences() = preferencesInMemory().filterKeys { it !in samplePrefs }
        fun liveFiles() = storesOnDisk().filterKeys { path ->
            !File(app.dataDir, path).startsWith(sample.dataDir) && samplePrefs.none { path == "shared_prefs/$it.xml" }
        }
        val prefsBefore = livePreferences()
        val diskBefore = liveFiles()
        assertEquals(emptyMap<String, Any?>(), prefsBefore.getValue(PROFILE_PREFS))
        assertTrue("the seeded database is measured", diskBefore.keys.any { it.endsWith(PROBE_DB) })

        if (fromMore) sampleSwitch().assertIsOff().performClick() else source(GooseSourceId.SampleData).performClick()
        openMore(sample = true)
        assertFalse(h.admission.isSampleMode)
        assertNull(sample.getSystemService(Context.BLUETOOTH_SERVICE))
        assertNull(sample.getSystemService(Context.COMPANION_DEVICE_SERVICE))
        assertSampleRestrictions(h)

        // A write to the same database name really succeeds, but in Sample's own directory.
        assertThrows(SampleContext.Refusal::class.java) { sample.getDatabasePath(liveDb.absolutePath) }
        assertNotEquals(liveDb, sample.getDatabasePath(PROBE_DB))
        sample.openOrCreateDatabase(PROBE_DB, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE probe(v INTEGER)")
            db.execSQL("INSERT INTO probe VALUES (2)")
            db.rawQuery("SELECT v FROM probe", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(2, it.getInt(0))
            }
        }
        editProfileAndSettings(sample)
        assertEquals(listOf("profile", "settings"), h.opened)
        assertEquals("live preferences during Sample", prefsBefore, livePreferences())
        assertEquals("live files during Sample", diskBefore, liveFiles())
        if (fromMore) {
            exitToLiveMore()
            row("Settings").performClick()
            compose.onNodeWithText("Imperial").assertIsDisplayed()
            compose.onNodeWithText("Fahrenheit").assertIsDisplayed()
            row("High contrast").assertIsOff()
            compose.onNodeWithTag("header.back").performClick()
            dock("More").assertIsSelected()
        } else {
            sampleSwitch().assertIsOn().performClick()
            assertOnSetup()
            consent().assertIsOff()
            assertNull(h.record)
        }
        assertFalse(inSample() || h.sampleOn || h.admission.isSampleMode)
        assertEquals("every live preference file", prefsBefore, livePreferences())
        assertEquals("live preferences and SQLite on disk", diskBefore, liveFiles())
        assertEquals(emptyMap<String, Any?>(), profilePrefs().all)
        assertEquals(0, h.prefs.writes)
        assertEquals(0, h.healthConnectReads)
        assertEquals(emptyList<RecordingRegistry.Launch>(), h.registry.launches)
        assertTrue(systemRequests().isEmpty())
    }

    @Test
    fun sampleFromSetupEditsProfileAndSettingsOnlyInSample() = theSandboxLeavesProfileAndSettingsAlone(fromMore = false)

    @Test
    fun sampleFromMoreEditsProfileAndSettingsOnlyInSample() = theSandboxLeavesProfileAndSettingsAlone(fromMore = true)

    @Test
    fun negativeControl_theSameDoorsOnLiveDataWriteTheProfileAndTheSettings() {
        assertTrue(NoopPrefs.commitConsent(NoopPrefs.of(app), Terms.CURRENT_VERSION, acceptedAt))
        assertTrue(NoopPrefs.commitOnboardingCompleted(NoopPrefs.of(app), AppChangelog.CURRENT_VERSION))
        val h = Harness()
        launchPages(h)
        NoopPrefs.setUnitSystem(app, UnitSystem.IMPERIAL)
        openMore()
        val before = preferencesInMemory()
        editProfileAndSettings(app)
        assertEquals(listOf("profile", "settings"), h.opened)
        assertEquals("female", profilePrefs().getString("sex", null))
        assertNotEquals(before, preferencesInMemory())
        // Pure black has no Settings row. Keep the live setter as a storage control.
        val pureBlack = NoopPrefs.pureOled(app)
        NoopPrefs.setPureOled(app, !pureBlack)
        assertEquals(!pureBlack, NoopPrefs.pureOled(app))

        // Deliberately use the wrong context. A leak into the live profile during
        // a Sample visit must still be detected by the in-memory comparison.
        assertTrue(profilePrefs().edit().clear().commit())
        sampleSwitch().assertIsOff().performClick()
        openMore(sample = true)
        val inSandbox = preferencesInMemory()
        ProfileStore.from(app).sex = "female"
        assertNotEquals("a forced live edit changes preferences", inSandbox, preferencesInMemory())
        assertEquals(mapOf("sex" to "female"), profilePrefs().all)
        exitToLiveMore()
    }

    /** In Sample Mode, all 4 doors navigate freely while live-only hardware/prefs doors stay closed. */
    @Test
    fun sampleModeNavigatesAllFourDoorsWhileGatingLiveHardwareAndPrefs() {
        val h = Harness()
        launch(h)
        source(GooseSourceId.SampleData).performClick()
        compose.waitForIdle()

        for ((tag, expected) in listOf(TO_JOURNAL_TAG to STUB_PAGE + GooseTab.Journal.name, TO_TRENDS_TAG to STUB_PAGE + GooseTab.Trends.name, TO_MORE_TAG to ON_MORE)) {
            compose.onNodeWithTag(tag).performClick()
            compose.waitForIdle()
            assertShell(expected)
        }
        assertEquals(0, h.prefs.writes)
        leaveSample()
        compose.waitForIdle()
        assertFalse(h.sampleOn)
        assertOnSetup()
    }

    // ---- 5. Loading and Unavailable never show Setup -----------------------------------------------------------

    @Test
    fun aLostJournalAnswerRefusesActionsAlreadyOnSetup() {
        val h = Harness()
        h.bus.accept(Intent(Intent.ACTION_VIEW, Uri.parse("goose://open/food")))
        launch(h, recordLaunches = false)
        consent().performClick()
        consent().assertIsOn()

        // The page is still up when another reader reports the journal unavailable.
        BiohackStoreProvider.noAnswer()
        source(GooseSourceId.ImportArchive).performClick()
        source(GooseSourceId.SampleData).performClick()
        skip().performClick()
        assertOnSetup()
        assertNoShell()
        assertFalse(h.sampleOn)
        assertTrue(systemRequests().isEmpty())
        assertEquals(0, h.prefs.writes)
        assertNull(h.record)
        assertEquals(1, h.bus.pending.value.size)
        assertTrue(h.taken.isEmpty())
    }

    @Test
    fun consentBeforeHistoryRequiresNativeReadinessAndDoesNotClaimAnEmptyStore() {
        val pending = LocalDataPresence.ConsentRequired
        assertEquals(GooseArrival.Setup, gooseArrival(false, false, pending, false))
        assertEquals(GooseArrival.Setup, gooseArrival(false, true, pending, false))
        assertEquals(GooseArrival.Hold, gooseArrival(true, false, pending, false))
        assertEquals(GooseArrival.Unavailable, gooseArrival(false, false, pending, false, storeUnavailable = true))
        assertEquals(GooseArrival.Hold, gooseArrival(false, false, pending, false,
            journalStart = com.noop.biohack.JournalStart.Asking))
    }

    @Test
    fun loadingAndUnavailableNeverShowSetup() {
        val h = Harness(presence = LocalDataPresence.Loading)
        // The canvas alone at first, and only "Opening your data" if the stores are slow: never Setup, at any moment.
        compose.mainClock.autoAdvance = false
        try {
            launch(h)
            compose.onNodeWithTag(GOOSE_ARRIVAL_HOLD_TAG).assertIsDisplayed()
            assertNoSetup()
            assertNoShell()
            assertEquals("the canvas alone", emptyList<String>(), textsOnScreen())
            compose.mainClock.advanceTimeBy(GOOSE_ARRIVAL_SLOW_MS + 100)
            assertEquals(listOf(GooseArrivalCopy.OPENING), textsOnScreen())
            assertNoSetup()
            assertNoShell()
        } finally {
            compose.mainClock.autoAdvance = true
        }

        h.presence = LocalDataPresence.Unavailable("SQLiteCantOpenDatabaseException: noop-core.sqlite")
        compose.waitForIdle()
        compose.onNodeWithTag(GOOSE_STORE_UNAVAILABLE_TAG).assertIsDisplayed()
        assertNoSetup()
        assertNoShell()
        compose.onNodeWithText(GooseArrivalCopy.UNAVAILABLE_TITLE).assertIsDisplayed()
        // The reason is for the log, not the screen.
        assertEquals(
            listOf(GooseArrivalCopy.UNAVAILABLE_TITLE, GooseArrivalCopy.UNAVAILABLE_BODY, GooseArrivalCopy.RESTART).sorted(),
            textsOnScreen().sorted(),
        )
        compose.onNodeWithText(GooseArrivalCopy.RESTART).performClick()
        assertEquals(1, h.restarts)
        assertEquals(0, h.prefs.writes)
        assertEquals(emptyList<RecordingRegistry.Launch>(), h.registry.launches)

        // Positive control: only a real answer from the stores shows Setup.
        h.presence = LocalDataPresence.VerifiedEmpty
        compose.waitForIdle()
        assertOnSetup()
    }

    @Test
    fun arrivalFollowsOneRuleForEveryCombination() {
        val loading = LocalDataPresence.Loading
        val unavailable = LocalDataPresence.Unavailable("locked")
        val empty = LocalDataPresence.VerifiedEmpty
        val data = LocalDataPresence.HasData(hasDailyHistory = true)
        // consent, Setup finished, stores -> where the app opens. Written out, not derived, so the rule is checked against it.
        val table = listOf(
            Triple(false, false, loading) to GooseArrival.Hold,
            Triple(false, false, unavailable) to GooseArrival.Unavailable,
            Triple(false, false, empty) to GooseArrival.Setup,
            Triple(false, false, data) to GooseArrival.Setup,
            Triple(false, true, loading) to GooseArrival.Hold,
            Triple(false, true, unavailable) to GooseArrival.Unavailable,
            Triple(false, true, empty) to GooseArrival.Setup,
            Triple(false, true, data) to GooseArrival.Setup,
            Triple(true, false, loading) to GooseArrival.Hold,
            Triple(true, false, unavailable) to GooseArrival.Unavailable,
            Triple(true, false, empty) to GooseArrival.Setup,
            Triple(true, false, data) to GooseArrival.Live,
            Triple(true, true, loading) to GooseArrival.Live,
            Triple(true, true, unavailable) to GooseArrival.Live,
            Triple(true, true, empty) to GooseArrival.Live,
            Triple(true, true, data) to GooseArrival.Live,
        )
        assertEquals("every combination is listed once", 16, table.map { it.first }.toSet().size)
        for ((given, expected) in table) {
            val (consent, onboarded, presence) = given
            val where = "consent=$consent onboarded=$onboarded $presence"
            val arrival = gooseArrival(consent, onboarded, presence, sampleActive = false)
            assertEquals(where, expected, arrival)
            // The sandbox is the shell, whatever is on record.
            assertEquals(where, GooseArrival.Live, gooseArrival(consent, onboarded, presence, sampleActive = true))
            if (presence === loading || presence === unavailable) assertNotEquals("$where must never be Setup", GooseArrival.Setup, arrival)
            if (!consent) assertNotEquals("$where reaches the live shell without consent", GooseArrival.Live, arrival)
        }
    }

    /** Negative control: a rule that reads "no data yet" as "empty" shows Setup while loading and for a locked store. */
    @Test
    fun negativeControl_treatingNoAnswerAsEmptyShowsSetupWhileLoadingAndWhenUnavailable() {
        fun naive(consent: Boolean, onboarded: Boolean, presence: LocalDataPresence) =
            if (!consent || (presence !is LocalDataPresence.HasData && !onboarded)) GooseArrival.Setup else GooseArrival.Live
        assertEquals(GooseArrival.Setup, naive(false, false, LocalDataPresence.Loading))
        assertEquals(GooseArrival.Setup, naive(true, false, LocalDataPresence.Unavailable("locked")))
        assertEquals(GooseArrival.Hold, gooseArrival(false, false, LocalDataPresence.Loading, sampleActive = false))
        assertEquals(GooseArrival.Unavailable, gooseArrival(true, false, LocalDataPresence.Unavailable("locked"), sampleActive = false))
    }

    @Test
    fun aReturningUserReacceptsChangedTermsAndStoresWithDataSkipSetup() {
        // Finished Setup under an earlier version: Setup comes back, says why, and Skip records the current version.
        val real = NoopPrefs.of(app)
        assertTrue(NoopPrefs.commitConsent(real, "1.0", Instant.parse("2026-01-01T00:00:00Z")))
        assertTrue(NoopPrefs.commitOnboardingCompleted(real, AppChangelog.CURRENT_VERSION))
        val h = Harness(presence = LocalDataPresence.HasData(hasDailyHistory = true))
        launch(h)
        assertOnSetup()
        compose.onNodeWithText(GooseSetupCopy.SUBTITLE_RETURNING).assertIsDisplayed()
        consent().assertIsOff()
        skip().performClick()
        compose.waitForIdle()
        assertOnSetup()
        assertEquals("the earlier record is untouched until the box is checked", "1.0", h.record?.version)
        consent().performClick()
        skip().performClick()
        compose.waitForIdle()
        assertShell(SHELL_LIVE)
        assertEquals(NoopPrefs.ConsentRecord(Terms.CURRENT_VERSION, acceptedAt.toString()), h.record)
    }

    @Test
    fun storesWithDataAndConsentOnRecordOpenTheShellAndRecordSetupAsFinished() {
        assertTrue(NoopPrefs.commitConsent(NoopPrefs.of(app), Terms.CURRENT_VERSION, acceptedAt))
        val h = Harness(presence = LocalDataPresence.HasData(hasBiohackData = true))
        launch(h)
        assertNoSetup()
        assertShell(SHELL_LIVE)
        assertTrue(h.state.onboarded)
        assertEquals("one synchronous write", 1 to 0, h.prefs.commits to h.prefs.applies)
        assertTrue(NoopPrefs.onboardingCompleted(NoopPrefs.of(app)))
    }

    // ---- 6. Deep links wait behind consent ---------------------------------------------------------------------

    private fun link(uri: String) = Intent(Intent.ACTION_VIEW, Uri.parse(uri))

    @Test
    fun deepLinksWaitBehindSetupAndTheSandboxAndAreTakenOnlyAfterConsent() {
        val h = Harness()
        h.bus.accept(link("goose://open/food"))
        h.bus.accept(link("goose://open/sleep_planner"))
        launch(h)
        assertOnSetup()
        assertNoShell()
        assertEquals(2, h.bus.pending.value.size)
        assertEquals(emptyList<GooseLinkAction>(), h.taken)

        // The sandbox is a shell, but not a way round consent: the links still wait.
        source(GooseSourceId.SampleData).performClick()
        compose.waitForIdle()
        assertShell(SHELL_SAMPLE)
        h.bus.accept(link("goose://shortcut/dose"))
        compose.waitForIdle()
        assertEquals("held in the sandbox", 3, h.bus.pending.value.size)
        assertEquals(emptyList<GooseLinkAction>(), h.taken)
        leaveSample()
        compose.waitForIdle()
        assertOnSetup()
        assertEquals(3, h.bus.pending.value.size)

        // Consent, then Skip: the shell takes every link, oldest first, each once.
        consent().performClick()
        skip().performClick()
        compose.waitForIdle()
        assertShell(SHELL_LIVE)
        assertEquals(
            listOf(
                GooseLinkAction.DockTarget(com.noop.ui.presenter.GooseDockDestination.journal(com.noop.ui.presenter.JournalSegment.Food)),
                GooseLinkAction.Page(encodeRoute(GooseRoute.SleepPlanner)!!),
                GooseLinkAction.Shortcut(GooseShortcut.Dose),
            ),
            h.taken,
        )
        assertEquals(emptyList<String>(), h.bus.pending.value)
    }

    @Test
    fun aHeldLinkIsNeverTakenWhateverElseIsTrue() {
        for (shellFree in listOf(false, true)) for (answered in listOf(false, true)) {
            assertFalse("held", gooseLinkMayBeTaken(holdLinks = true, shellFree = shellFree, alreadyAnswered = answered))
            assertEquals(shellFree || answered, gooseLinkMayBeTaken(holdLinks = false, shellFree = shellFree, alreadyAnswered = answered))
        }
        // The arrival gate holds queued links without consent and inside the sandbox, consuming once only after consent + live shell entry.
        val h = Harness()
        h.bus.accept(link("goose://open/food"))
        launch(h)
        assertEquals(emptyList<GooseLinkAction>(), h.taken)
        source(GooseSourceId.SampleData).performClick()
        compose.waitForIdle()
        assertEquals("links stay held inside the sandbox", emptyList<GooseLinkAction>(), h.taken)
        leaveSample()
        compose.waitForIdle()
        consent().performClick()
        skip().performClick()
        compose.waitForIdle()
        assertEquals(listOf<GooseLinkAction>(GooseLinkAction.DockTarget(GooseDockDestination.journal(JournalSegment.Food))), h.taken)
        assertTrue(h.bus.pending.value.isEmpty())
    }

    /** Negative control: a shell that is not told to hold takes the link inside the sandbox, with no consent given. */
    @Test
    fun negativeControl_aShellThatIsNotToldToHoldTakesTheLinkInsideTheSandbox() {
        val h = Harness()
        h.bus.accept(link("goose://open/food"))
        var hold by mutableStateOf(true)
        compose.setContent { GooseTheme { StubShell(h, GooseShellEntry(sampleActive = true, holdLinks = hold)) } }
        compose.waitForIdle()
        assertEquals(emptyList<GooseLinkAction>(), h.taken)
        assertEquals(1, h.bus.pending.value.size)
        hold = false
        compose.waitForIdle()
        assertEquals(listOf<GooseLinkAction>(GooseLinkAction.DockTarget(GooseDockDestination.journal(JournalSegment.Food))), h.taken)
        assertEquals("the link is gone, opened without consent", emptyList<String>(), h.bus.pending.value)
    }

    // ---- 7. Copy ----------------------------------------------------------------------------------------------

    /** `GooseGlossaryBoundaryTest`'s own predicate, called on its private companion so this check cannot drift from it. */
    private val glossaryBannedTokensIn: (String) -> List<String> = run {
        val companion = GooseGlossaryBoundaryTest::class.java.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
        val method = companion.javaClass.getDeclaredMethod("bannedTokensIn", String::class.java).apply { isAccessible = true }
        return@run { text: String ->
            @Suppress("UNCHECKED_CAST")
            method.invoke(companion, text) as List<String>
        }
    }

    /** The glossary rule, plus what Setup and More may never say in any form: the donor app's name, opcodes, `MG`. */
    private fun copyViolations(text: String): List<String> = glossaryBannedTokensIn(text) + listOfNotNull(
        "noop".takeIf { text.contains(it, ignoreCase = true) },
        "opcode".takeIf { text.contains(it, ignoreCase = true) },
        "MG".takeIf { Regex("""\bMG\b""").containsMatchIn(text) },
    )

    private fun textsOnScreen(): List<String> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
            .filter { it.layoutInfo.isPlaced || !hasTestTag(GOOSE_HEADER_TITLE_TAG).matches(it) }
            .flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }

    @Test
    fun everyStringOnSetupAndTheSourceRowsPassesTheRealGlossaryPredicate() {
        // What the screens actually draw: Setup unchecked, Setup asking for consent, and More in both modes.
        val drawn = mutableListOf<String>()
        val h = Harness()
        launch(h)
        drawn += textsOnScreen()
        skip().performClick()
        compose.waitForIdle()
        drawn += textsOnScreen()
        source(GooseSourceId.SampleData).performClick()
        compose.onNodeWithTag(TO_MORE_TAG).performClick()
        compose.waitForIdle()
        drawn += textsOnScreen()
        assertTrue("Setup's lines were read off the screen", GooseSetupCopy.HEADLINE in drawn && GooseSetupCopy.CONSENT_NEEDED in drawn)
        assertTrue("the sandbox's lines were read off the screen", "Exit Sample Data" in drawn)

        // And every line they can draw in a state not reached above.
        val possible = GooseSetupCopy.all(Terms.CURRENT_VERSION) + GooseArrivalCopy.all + GooseArchiveCopy.all +
            GooseHealthConnectRead.entries.mapNotNull { it.scope } +
            listOf(GooseArchiveStep.Working(true), GooseArchiveStep.Working(false), GooseArchiveStep.Imported, GooseArchiveStep.ImportFailed).mapNotNull { it.scope() } +
            (gooseSources({}, {}, {}, {}) + gooseSources(null, null, null, null, onExitSampleData = {})).flatMap { listOf(it.title, it.scope) } +
            restoreMessages.map { gooseRestoreFailure(it).copy } +
            // The full terms sheet behind Setup's link, as the default locale resolves it.
            (Terms.points.flatMap { listOf(it.first, it.second) } + Terms.attestations + listOf(R.string.terms_attest_head, R.string.terms_footer))
                .map { app.getString(it) } + listOf("Terms of Use")
        assertTrue("${possible.size} lines", possible.size > 45)
        for (text in (drawn + possible).distinct()) assertEquals("\"$text\"", emptyList<String>(), copyViolations(text))
    }

    /** The restore's own messages, as `DataBackup` and `CoreBackup` write them: several name files and internals. */
    private val restoreMessages = listOf(
        "That file is not a NOOP backup - it doesn't look like a .noopbak archive or a SQLite database.",
        "The backup archive doesn't contain a database file.",
        "Could not read the chosen file: zip END header not found",
        "Could not open the chosen file.",
        "This backup file is damaged, so nothing was restored. Your current data is untouched. Try an earlier backup file.",
        "Import failed: The archive could not be verified. Your current data is unchanged.",
        "Import failed: boom Both stores were rolled back to your previous data.",
        "Import failed: boom Rollback did not complete cleanly; recovery remains locked until repaired.",
        "Import failed: A previous restore is still quarantined. Reconcile recovery before restoring again.",
        "Import failed: Restore is committed. Restart to finish verifying the stores.",
        "Import failed: The core was restored. Restart before continuing.",
        "Restore is unavailable while in Sample mode.",
        "Restore was rejected by writer admission or recovery quarantine.",
        "Restore cannot run inside another active write.",
        "Import failed: noStagedFile",
    )

    @Test
    fun aRestoreFailureIsSaidInPlainWordsAndKeepsWhatMatters() {
        // The raw messages would not pass: that is why they are read and never shown.
        assertTrue(restoreMessages.any { copyViolations(it).isNotEmpty() })
        for (message in restoreMessages) assertEquals(message, emptyList<String>(), copyViolations(gooseRestoreFailure(message).copy))
        // A restart that is owed is still asked for, and "your data is unchanged" is said only when the restore said so.
        for (message in restoreMessages.filter { it.contains("Restart") || it.contains("locked") || it.contains("quarantine") }) {
            assertTrue(message, gooseRestoreFailure(message).restart)
        }
        assertFalse(gooseRestoreFailure(restoreMessages[4]).restart)
        assertTrue(gooseRestoreFailure(restoreMessages[4]).copy.contains("unchanged"))
        assertTrue(gooseRestoreFailure(restoreMessages[6]).copy.contains("put back"))
        assertFalse("an unknown failure claims nothing about the data", gooseRestoreFailure("Import failed: noStagedFile").copy.contains("unchanged"))
    }

    /** Negative control: the copy rule does flag what Setup and More must never say. */
    @Test
    fun negativeControl_bannedCopyIsCaughtByTheSameRule() {
        assertEquals(listOf(".noopbak", "noop"), copyViolations("WHOOP or .noopbak"))
        assertEquals(listOf("WHOOP CSV"), copyViolations("Import WHOOP CSV / Backup"))
        assertEquals(listOf("NOOP", "noop"), copyViolations("Welcome to NOOP."))
        assertEquals(listOf("noop"), copyViolations("Noop archive"))
        assertEquals(listOf("opcode"), copyViolations("ACK opcode 23 pending"))
        assertEquals(listOf("MG"), copyViolations("WHOOP 5.0 / MG"))
        assertEquals(listOf("NO DATA"), copyViolations("NO DATA"))
        assertEquals(emptyList<String>(), copyViolations("38 mg caffeine"))
        assertEquals(emptyList<String>(), copyViolations(GooseSetupCopy.HEADLINE))
    }

    // ---- Live wiring of the four rows --------------------------------------------------------------------------

    /** Declares what the manifest declares for Health Connect, history included, with one selected type left out. */
    private fun declareHealthConnectPermissions(): Set<String> {
        val selected = HealthConnectImporter.permissionsFor(HealthConnectImporter.selectedTypes(app))
        assertTrue("a new install has a selection", selected.size >= 3)
        val declared = selected - HealthConnectImporter.ImportType.HYDRATION.permission + HealthConnectImporter.HISTORY_PERMISSION
        shadowOf(app.packageManager).installPackage(
            PackageInfo().apply {
                packageName = app.packageName
                requestedPermissions = declared.toTypedArray()
            },
        )
        HealthConnectSyncCoordinator.sdkStatusOverride = { HealthConnectClient.SDK_AVAILABLE }
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { emptySet() }
        return declared
    }

    @Test
    fun healthConnectAsksOnlyForTheBoundedDayZeroPermissionsThenReadsThirtyDays() {
        val declared = declareHealthConnectPermissions()
        val selected = HealthConnectImporter.permissionsFor(HealthConnectImporter.selectedTypes(app))
        val h = Harness()
        launch(h)
        consent().performClick()
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()

        // One request, after the tap, for exactly the selected types this build declares.
        val launch = h.registry.launches.single()
        @Suppress("UNCHECKED_CAST")
        val asked = launch.input as Set<String>
        assertEquals(selected intersect declared, asked)
        assertEquals(HealthConnectImporter.day0RequestPermissions(app, HealthConnectImporter.selectedTypes(app)), asked)
        assertFalse("the history permission is never asked for", HealthConnectImporter.HISTORY_PERMISSION in asked)
        assertTrue("it was there to be asked for", HealthConnectImporter.HISTORY_PERMISSION in declared)
        assertFalse("a selected type the build does not declare is not asked for", HealthConnectImporter.ImportType.HYDRATION.permission in asked)
        // Consent was on disk before the dialog, nothing has been read yet, and the row says what it is waiting for.
        assertEquals(Terms.CURRENT_VERSION, h.record?.version)
        assertEquals(0, h.healthConnectReads)
        assertOnSetup()
        compose.onNodeWithText(GooseHealthConnectRead.Asking.scope!!).assertIsDisplayed()

        // Denied: the row says so, Setup stays, nothing is read.
        compose.runOnIdle { h.registry.dispatchResult(launch.requestCode, emptySet<String>()) }
        compose.waitForIdle()
        compose.onNodeWithText(GooseHealthConnectRead.NotGranted.scope!!).assertIsDisplayed()
        assertEquals(0, h.healthConnectReads)
        assertOnSetup()
        assertFalse(h.state.onboarded)

        // Granted: the bounded read runs once and Setup is finished.
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        val second = h.registry.launches.last()
        assertEquals(2, h.registry.launches.size)
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { asked }
        compose.runOnIdle { h.registry.dispatchResult(second.requestCode, asked) }
        compose.waitForIdle()
        assertEquals(1, h.healthConnectReads)
        assertShell(SHELL_LIVE)
        assertTrue(h.state.onboarded && NoopPrefs.onboardingCompleted(NoopPrefs.of(app)))
    }

    @Test
    fun healthConnectAlreadyGrantedReadsWithoutADialogAndAFailedReadStaysOnSetup() {
        declareHealthConnectPermissions()
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { HealthConnectImporter.PERMISSIONS }
        val h = Harness()
        h.healthConnectStatus = HealthConnectImporter.SyncStatus.FAILED
        launch(h)
        consent().performClick()
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        assertEquals("nothing left to ask for", emptyList<RecordingRegistry.Launch>(), h.registry.launches)
        assertEquals(1, h.healthConnectReads)
        assertOnSetup()
        compose.onNodeWithText(GooseHealthConnectRead.Failed.scope!!).assertIsDisplayed()
        assertFalse(h.state.onboarded)

        h.healthConnectStatus = HealthConnectImporter.SyncStatus.EMPTY
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        assertEquals(2, h.healthConnectReads)
        assertShell(SHELL_LIVE)

        // Day-0 permission calculation stays strictly bounded and never requests full-history access.
        val boundedDay0 = HealthConnectImporter.day0RequestPermissions(app, HealthConnectImporter.selectedTypes(app))
        assertTrue(boundedDay0.isNotEmpty())
        assertFalse(HealthConnectImporter.HISTORY_PERMISSION in boundedDay0)
    }

    @Test
    fun healthConnectThatIsNotInstalledSaysSoAndAsksForNothing() {
        declareHealthConnectPermissions()
        HealthConnectSyncCoordinator.sdkStatusOverride = { HealthConnectClient.SDK_UNAVAILABLE }
        val h = Harness()
        launch(h)
        consent().performClick()
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(GooseHealthConnectRead.NotAvailable.scope!!).assertIsDisplayed()
        assertEquals(emptyList<RecordingRegistry.Launch>(), h.registry.launches)
        assertEquals(0, h.healthConnectReads)
        assertOnSetup()
    }

    @Test
    fun theStrapRowOpensThePairingPageAndAsksForBluetoothOnlyThere() {
        // The full root reads pending receipts even when Devices is its first route.
        process.provideJournal()
        val h = Harness()
        shadowOf(app).denyPermissions(*blePermissions())
        val owner = ViewModelProvider(compose.activity)
        h.state = GooseArrivalState(h.prefs, now = { acceptedAt })
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            Gate(h, recordLaunches = true) { entry ->
                GooseRoot(owner[AppViewModel::class.java], h.bus, entry = entry)
            }
        }
        assertOnSetup()
        source(GooseSourceId.WhoopStrap).performClick()
        assertOnSetup()
        compose.onNodeWithTag("screen.devices").assertDoesNotExist()
        assertTrue(h.registry.launches.isEmpty())
        consent().performClick()
        source(GooseSourceId.WhoopStrap).performClick()
        fun assertPairingOnly() {
            compose.onNodeWithTag("screen.devices").assertIsDisplayed()
            compose.runOnIdle {
                val router = checkNotNull(GooseActiveFocus.activeRouter)
                assertEquals(listOf(1L to GooseRoute.Devices), router.stack.toList())
            }
            assertEquals("neither Setup nor Devices requests on arrival", emptyList<RecordingRegistry.Launch>(), h.registry.launches)
        }
        assertPairingOnly()
        assertEquals(Terms.CURRENT_VERSION, h.record?.version)
        assertTrue(h.state.onboarded)
        restoration.emulateSavedInstanceStateRestore()
        assertPairingOnly()
        row("WHOOP 4.0").assertIsEnabled().performClick()
        compose.waitForIdle()
        val request = h.registry.launches.single()
        assertTrue(request.contract is ActivityResultContracts.RequestMultiplePermissions)
        assertEquals(
            setOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
            (request.input as Array<*>).toSet(),
        )
        assertTrue(systemRequests().isEmpty())
    }

    @Test
    fun aGooseBackupIsRestoredOnlyAfterTheReplaceConfirmation() {
        val h = Harness()
        h.pickedIsBackup = true
        val backup = Uri.parse("content://files/goose-backup")
        launch(h)
        consent().performClick()

        fun pick(): RecordingRegistry.Launch {
            source(GooseSourceId.ImportArchive).performClick()
            compose.waitForIdle()
            val launch = h.registry.launches.last()
            assertTrue("the file picker", launch.contract is ActivityResultContracts.OpenDocument)
            compose.runOnIdle { h.registry.dispatchResult(launch.requestCode, backup) }
            compose.waitForIdle()
            return launch
        }

        // Picking the file replaces nothing: it asks first.
        pick()
        compose.onNodeWithText(GooseArchiveCopy.REPLACE_TITLE).assertIsDisplayed()
        compose.onNodeWithText(GooseArchiveCopy.REPLACE_BODY).assertIsDisplayed()
        assertEquals("nothing is restored before the confirmation", emptyList<Pair<Uri, Boolean>>(), h.restored)
        compose.onNodeWithText(GooseArchiveCopy.CANCEL).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(GooseArchiveCopy.REPLACE_TITLE).assertCountEquals(0)
        assertEquals("cancelling restores nothing", emptyList<Pair<Uri, Boolean>>(), h.restored)
        assertOnSetup()

        // Over the size limit: a second explicit go-ahead.
        h.restoreResult = DataBackup.ImportResult.TooLarge("too large", 1L)
        pick()
        compose.onNodeWithText(GooseArchiveCopy.REPLACE).performClick()
        compose.waitForIdle()
        assertEquals(listOf(backup to false), h.restored)
        compose.onNodeWithText(GooseArchiveCopy.TOO_LARGE).assertIsDisplayed()
        h.restoreResult = DataBackup.ImportResult.NeedsRestart()
        compose.onNodeWithText(GooseArchiveCopy.RESTORE_ANYWAY).performClick()
        compose.waitForIdle()
        assertEquals(listOf(backup to false, backup to true), h.restored)
        compose.onNodeWithText(GooseArchiveCopy.RESTORED_TITLE).assertIsDisplayed()
        assertEquals(0, h.restarts)
        compose.onNodeWithText(GooseArchiveCopy.RESTART).performClick()
        assertEquals(1, h.restarts)
        assertEquals("a restore is not a WHOOP import", emptyList<Uri>(), h.imported)

        // Scratch SQLite verification: before confirmation and on Cancel, existing rows and file checksum remain unchanged;
        // backup classification distinguishes `.noopbak` archives from WHOOP exports.
        val scratchDb = seedDatabase()
        fun readScratchRow(): Int =
            app.openOrCreateDatabase(PROBE_DB, Context.MODE_PRIVATE, null).use { db ->
                db.rawQuery("SELECT v FROM probe ORDER BY rowid DESC LIMIT 1", null).use { c ->
                    assertTrue(c.moveToFirst())
                    c.getInt(0)
                }
            }
        assertTrue(com.noop.data.BackupSync.isBackupFile("goose-2026-12-16.noopbak"))
        assertFalse(com.noop.data.BackupSync.isBackupFile("whoop-export.zip"))
        val checksumBefore = scratchDb.readBytes().contentHashCode()
        assertEquals(1, readScratchRow())
        assertEquals(checksumBefore, scratchDb.readBytes().contentHashCode())
    }

    @Test
    fun aFailedRestoreSaysWhatHappenedAndAWhoopExportIsMergedWithoutAConfirmation() {
        val h = Harness()
        val file = Uri.parse("content://files/picked")
        launch(h)
        consent().performClick()

        fun pick() {
            source(GooseSourceId.ImportArchive).performClick()
            compose.waitForIdle()
            val launch = h.registry.launches.last()
            compose.runOnIdle { h.registry.dispatchResult(launch.requestCode, file) }
            compose.waitForIdle()
        }

        h.pickedIsBackup = true
        h.restoreResult = DataBackup.ImportResult.Failed(restoreMessages[0])
        pick()
        compose.onNodeWithText(GooseArchiveCopy.REPLACE).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(gooseRestoreFailure(restoreMessages[0]).copy).assertIsDisplayed()
        compose.onAllNodesWithText(restoreMessages[0]).assertCountEquals(0)
        compose.onNodeWithText(GooseArchiveCopy.OK).performClick()
        compose.waitForIdle()
        assertOnSetup()
        assertFalse(h.state.onboarded)

        // A WHOOP export with nothing in it: said on the row, Setup stays.
        h.pickedIsBackup = false
        h.importRows = 0
        pick()
        compose.onAllNodesWithText(GooseArchiveCopy.REPLACE_TITLE).assertCountEquals(0)
        compose.onNodeWithText(GooseArchiveStep.ImportFailed.scope()!!).assertIsDisplayed()
        assertEquals(listOf(file), h.imported)
        assertOnSetup()

        // A WHOOP export with rows: merged, no confirmation (nothing is replaced), and Setup is finished.
        h.importRows = 30
        pick()
        assertEquals(listOf(file, file), h.imported)
        assertEquals("only the one confirmed restore ran", 1, h.restored.size)
        assertShell(SHELL_LIVE)
        assertTrue(h.state.onboarded)
    }

    @Test
    fun theTermsLinkOpensTheFullTermsAndAcceptsNothing() {
        val h = Harness()
        launch(h)
        compose.onNodeWithTag(GOOSE_SETUP_TERMS_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(GOOSE_TERMS_SHEET_TAG).assertExists()
        // The version is named twice now: under the checkbox, and at the head of the sheet.
        compose.onAllNodesWithText(GooseSetupCopy.version(Terms.CURRENT_VERSION)).assertCountEquals(2)
        for ((head, _) in Terms.points) compose.onNodeWithText(app.getString(head)).assertExists()
        for (statement in Terms.attestations) compose.onNodeWithText(app.getString(statement)).assertExists()
        assertEquals(0, h.prefs.writes)
        assertNull(h.record)
        assertFalse(h.state.consentAccepted)
        assertEquals(emptyList<RecordingRegistry.Launch>(), h.registry.launches)
    }

    // ---- Source transactions: who owns the launcher, and how many times one tap counts (R2b findings 2 and 4) ----

    /** Someone who finished Setup under version 1.0 and has data: accepting the terms is all the rule needs. */
    private fun returningUserWithData(): Harness {
        assertTrue(NoopPrefs.commitConsent(NoopPrefs.of(app), "1.0", Instant.parse("2026-01-01T00:00:00Z")))
        assertTrue(NoopPrefs.commitOnboardingCompleted(NoopPrefs.of(app), AppChangelog.CURRENT_VERSION))
        return Harness(presence = LocalDataPresence.HasData(hasDailyHistory = true))
    }

    @Test fun probeTodayReadOutsideLane() = assertPureTodayReads(legacyAge = null)

    @Test fun probeTodayReadWithLegacyAge() = assertPureTodayReads(legacyAge = 57)

    private fun assertPureTodayReads(legacyAge: Int?) {
        if (legacyAge != null) {
            assertTrue(profilePrefs().edit().putInt("age", legacyAge).commit())
            assertTrue(NoopPrefs.commitConsent(NoopPrefs.of(app), Terms.CURRENT_VERSION, acceptedAt))
            assertTrue(NoopPrefs.commitOnboardingCompleted(NoopPrefs.of(app), AppChangelog.CURRENT_VERSION))
        }
        val before = preferencesInMemory()
        val h = Harness()
        launch(h)
        fun readToday() {
            val profile = ProfileStore.from(app)
            assertEquals(legacyAge, profile.age)
            assertEquals(legacyAge, profile.dateOfBirth?.let { GooseAge.years(it, LocalDate.now()) })
            assertEquals(before, preferencesInMemory())
        }
        compose.runOnIdle { readToday() }
        if (legacyAge != null) {
            compose.onNodeWithTag(TO_MORE_TAG).performClick()
            compose.waitForIdle()
        }
        source(GooseSourceId.SampleData).performClick()
        assertShell(SHELL_SAMPLE)
        compose.runOnIdle { readToday() }
        leaveSample()
        compose.waitForIdle()
        assertFalse(h.sampleOn)
        compose.runOnIdle { readToday() }
    }

    @Test fun probeHealthDialogRecreation() {
        declareHealthConnectPermissions()
        val h = returningUserWithData()
        val restoration = launchRestorable(h)
        consent().performClick()
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        val request = h.registry.launches.single()
        @Suppress("UNCHECKED_CAST")
        val asked = request.input as Set<String>
        assertFalse(HealthConnectImporter.HISTORY_PERMISSION in asked)
        recreateAfterConsent(h, restoration)
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { asked }
        compose.runOnIdle { h.registry.dispatchResult(request.requestCode, asked) }
        compose.waitForIdle()
        assertEquals(1, h.registry.launches.size)
        assertEquals(1, h.healthConnectReads)
        assertTrue(h.errors.isEmpty())
        assertShell(SHELL_LIVE)
    }

    @Test fun probeRecreateDuringClassification() = recreateDuringClassification(backup = false)

    @Test fun backupClassificationSurvivesRecreationAndStillAsksToReplace() = recreateDuringClassification(backup = true)

    @Test fun sampleCancelsTheRetainedFileClassification() {
        val h = returningUserWithData()
        val slow = CompletableDeferred<Boolean>()
        h.classifying = slow
        val restoration = launchRestorable(h)
        selectArchive(h, Uri.parse("content://files/slow.zip"))
        recreateAfterConsent(h, restoration)
        source(GooseSourceId.SampleData).performClick()
        assertShell(SHELL_SAMPLE)
        leaveSample()
        assertShell(SHELL_LIVE)
        // Deliver the old result after returning to live, when the live eligibility check alone would pass.
        compose.runOnIdle { slow.complete(false) }
        compose.waitForIdle()
        assertEquals(GooseArchiveStep.Idle, h.backend.archive.step)
        assertTrue(h.imported.isEmpty() && h.restored.isEmpty())
    }

    @Test fun classificationFailureLeavesTheRetryOnSetup() {
        val h = returningUserWithData()
        val slow = CompletableDeferred<Boolean>()
        h.classifying = slow
        val restoration = launchRestorable(h)
        selectArchive(h, Uri.parse("content://files/unavailable.zip"))
        recreateAfterConsent(h, restoration)
        compose.runOnIdle { slow.completeExceptionally(java.io.FileNotFoundException()) }
        compose.onNodeWithText(GooseArchiveStep.ImportFailed.scope()!!).assertIsDisplayed()
        assertOnSetup()
        assertNoShell()
        source(GooseSourceId.ImportArchive).performClick()
        compose.waitForIdle()
        assertEquals(2, h.registry.launches.size)
        assertTrue(h.imported.isEmpty() && h.errors.isEmpty())
    }

    private fun recreateDuringClassification(backup: Boolean) {
        val h = returningUserWithData()
        val slow = CompletableDeferred<Boolean>()
        h.classifying = slow
        val restoration = launchRestorable(h)
        val file = Uri.parse("content://files/slow")
        selectArchive(h, file)
        val operation = h.backend.archive.step as GooseArchiveStep.Classifying
        assertEquals(file, operation.uri)
        assertTrue(h.imported.isEmpty())
        recreateAfterConsent(h, restoration)
        assertEquals(operation, h.backend.archive.step)
        compose.runOnIdle { slow.complete(backup) }
        compose.waitForIdle()
        assertEquals(1, h.registry.launches.size)
        if (backup) {
            compose.onNodeWithText(GooseArchiveCopy.REPLACE_TITLE).assertIsDisplayed()
            assertTrue(h.imported.isEmpty() && h.restored.isEmpty())
            compose.onNodeWithText(GooseArchiveCopy.CANCEL).performClick()
            assertTrue(h.restored.isEmpty())
        } else {
            assertEquals(listOf(file), h.imported)
        }
        assertTrue(h.errors.isEmpty())
        assertShell(SHELL_LIVE)
    }

    @Test fun probeRestoreRestartSurvivesRotation() = rotateDuringRestore(after = false)

    @Test fun probeRestoreRestartSurvivesAfterCompletion() = rotateDuringRestore(after = true)

    @Test fun restartRequiredFailureSurvivesRecreation() = rotateDuringRestore(after = true, failure = true)

    private fun rotateDuringRestore(after: Boolean, failure: Boolean = false) {
        val h = returningUserWithData()
        h.pickedIsBackup = true
        val slow = CompletableDeferred<Unit>()
        h.restoreWait = slow
        if (failure) h.restoreResult = DataBackup.ImportResult.Failed("restart required")
        val restoration = launchRestorable(h)
        val file = Uri.parse("content://files/selected.noopbak")
        selectArchive(h, file)
        compose.onNodeWithText(GooseArchiveCopy.REPLACE).performClick()
        compose.onNodeWithText(GooseArchiveCopy.WORKING).assertIsDisplayed()
        if (after) {
            compose.runOnIdle { slow.complete(Unit) }
            compose.onNodeWithText(GooseArchiveCopy.RESTART).assertIsDisplayed()
        }
        recreateAfterConsent(h, restoration)
        if (!after) {
            compose.onNodeWithText(GooseArchiveCopy.WORKING).assertIsDisplayed()
            compose.runOnIdle { slow.complete(Unit) }
        }
        assertNoShell()
        if (!failure) compose.onNodeWithText(GooseArchiveCopy.RESTORED_TITLE).assertIsDisplayed()
        compose.onNodeWithText(GooseArchiveCopy.RESTART).performClick()
        assertEquals(listOf(file to false), h.restored)
        assertEquals(1, h.restarts)
        assertTrue(h.errors.isEmpty())
    }

    @Test fun probeOneRestoreWithSlowResult() {
        val h = Harness()
        val slow = CompletableDeferred<Unit>()
        h.restoreWait = slow
        val file = pickABackup(h)
        val replace = semanticsClick(GooseArchiveCopy.REPLACE)
        compose.runOnIdle {
            replace()
            replace()
        }
        compose.onNodeWithText(GooseArchiveCopy.WORKING).assertIsDisplayed()
        assertEquals(listOf(file to false), h.restored)
        compose.runOnIdle { slow.complete(Unit) }
        compose.onNodeWithText(GooseArchiveCopy.RESTART).assertIsDisplayed()
        assertEquals(listOf(file to false), h.restored)
    }

    private fun selectArchive(h: Harness, file: Uri) {
        consent().performClick()
        source(GooseSourceId.ImportArchive).performClick()
        compose.waitForIdle()
        compose.runOnIdle { h.registry.dispatchResult(h.registry.launches.single().requestCode, file) }
        compose.waitForIdle()
    }

    private fun recreateAfterConsent(h: Harness, restoration: StateRestorationTester) {
        h.state = GooseArrivalState(h.prefs, now = { acceptedAt })
        assertTrue(h.state.consentAccepted && h.state.onboarded)
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertOnSetup()
        assertNoShell()
    }

    /** The examiner's `probeUpdatedTermsArchive`: the pick made while reaccepting the terms is imported, not dropped. */
    @Test
    fun reacceptingTermsThenImportingKeepsSetupUntilThePickedFileIsImported() {
        val h = returningUserWithData()
        val file = Uri.parse("content://files/export.zip")
        launch(h)
        assertOnSetup()
        consent().performClick()
        source(GooseSourceId.ImportArchive).performClick()
        compose.waitForIdle()

        // Consent is on disk and would open the shell, but the picker is open: Setup, which owns it, stays.
        assertEquals(Terms.CURRENT_VERSION, h.record?.version)
        assertTrue(h.state.consentAccepted && h.state.onboarded)
        assertOnSetup()
        assertNoShell()
        val pick = h.registry.launches.single()
        assertTrue(pick.contract is ActivityResultContracts.OpenDocument)

        var delivered = false
        compose.runOnIdle { delivered = h.registry.dispatchResult(pick.requestCode, file) }
        compose.waitForIdle()
        assertTrue("the picker's answer reached a registered launcher", delivered)
        assertEquals("the picked file was imported", listOf(file), h.imported)
        assertEquals(emptyList<Throwable>(), h.errors)
        // The import is over, so the shell opens.
        assertNoSetup()
        assertShell(SHELL_LIVE)
    }

    private fun launchWithDelayedHealthGrants(h: Harness): RecordingRegistry.Launch {
        val grants = CompletableDeferred<Set<String>>()
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { grants.await() }
        launch(h)
        consent().performClick()
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        assertTrue(h.state.consentAccepted)
        assertOnSetup()
        assertEquals("nothing is asked before the grants are known", emptyList<RecordingRegistry.Launch>(), h.registry.launches)

        compose.runOnIdle { grants.complete(emptySet()) }
        compose.waitForIdle()
        assertEquals("no launch from an unregistered launcher", emptyList<Throwable>(), h.errors)
        val dialog = h.registry.launches.single()
        assertOnSetup()
        compose.onNodeWithText(GooseHealthConnectRead.Asking.scope!!).assertIsDisplayed()
        return dialog
    }

    /** A returning user already completed Setup. Denial ends the permission hold without importing anything. */
    @Test
    fun reacceptingTermsThenDenyingHealthConnectReleasesTheLauncherWithoutReading() {
        declareHealthConnectPermissions()
        val h = returningUserWithData()
        val dialog = launchWithDelayedHealthGrants(h)
        compose.runOnIdle { assertTrue(h.registry.dispatchResult(dialog.requestCode, emptySet<String>())) }
        compose.waitForIdle()
        assertEquals(0, h.healthConnectReads)
        assertEquals(1, h.registry.launches.size)
        assertEquals(emptyList<Throwable>(), h.errors)
        assertNoSetup()
        assertShell(SHELL_LIVE)
    }

    /** A first-time user still needs Setup after denial and can retry from the disconnected row. */
    @Test
    fun freshSetupKeepsHealthConnectRetryAfterDelayedDenial() {
        val declared = declareHealthConnectPermissions()
        val h = Harness()
        val dialog = launchWithDelayedHealthGrants(h)
        compose.runOnIdle { h.registry.dispatchResult(dialog.requestCode, emptySet<String>()) }
        compose.waitForIdle()
        compose.onNodeWithText(GooseHealthConnectRead.NotGranted.scope!!).assertIsDisplayed()
        assertEquals(0, h.healthConnectReads)
        assertOnSetup()

        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        val retryDialog = h.registry.launches.last()
        assertEquals(2, h.registry.launches.size)
        grantHealthAndAssertSingleRead(h, retryDialog, declared)
    }

    /** The examiner's `probeUpdatedTermsHealth`: the grants answer arrives late and the dialog still opens, once. */
    @Test
    fun reacceptingTermsThenHealthConnectKeepsTheLauncherForTheLateGrantsAnswer() {
        val declared = declareHealthConnectPermissions()
        val h = returningUserWithData()
        val dialog = launchWithDelayedHealthGrants(h)
        grantHealthAndAssertSingleRead(h, dialog, declared)
    }

    private fun grantHealthAndAssertSingleRead(h: Harness, dialog: RecordingRegistry.Launch, declared: Set<String>) {
        @Suppress("UNCHECKED_CAST")
        val asked = dialog.input as Set<String>
        assertTrue(asked.isNotEmpty() && declared.containsAll(asked))
        assertEquals(0, h.healthConnectReads)
        assertOnSetup()
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { asked }
        compose.runOnIdle { assertTrue(h.registry.dispatchResult(dialog.requestCode, asked)) }
        compose.waitForIdle()
        assertEquals(1, h.healthConnectReads)
        assertEquals(emptyList<Throwable>(), h.errors)
        assertShell(SHELL_LIVE)
    }

    /** The examiner's `probeDelayedFreshHealthAndSample`: a grants answer that arrives inside the sandbox asks nothing. */
    @Test
    fun enteringTheSandboxWhileHealthConnectIsStillCheckingAsksForNothingAndThrowsNothing() {
        declareHealthConnectPermissions()
        val h = Harness()
        val grants = CompletableDeferred<Set<String>>()
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { grants.await() }
        launch(h)
        consent().performClick()
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(GooseHealthConnectRead.Asking.scope!!).assertIsDisplayed()
        val commits = h.prefs.commits

        source(GooseSourceId.SampleData).performClick()
        compose.waitForIdle()
        assertTrue(h.sampleOn)
        compose.runOnIdle { grants.complete(emptySet()) }
        compose.waitForIdle()
        assertEquals(emptyList<Throwable>(), h.errors)
        assertEquals("no system dialog inside the sandbox", emptyList<RecordingRegistry.Launch>(), h.registry.launches)
        assertEquals(0, h.healthConnectReads)
        assertEquals("nothing saved inside the sandbox", commits to 0, h.prefs.commits to h.prefs.applies)
        assertFalse(h.state.onboarded)

        // Back on Setup the row is idle again, and a new tap starts a new request of its own.
        leaveSample()
        compose.waitForIdle()
        assertOnSetup()
        compose.onAllNodesWithText(GooseHealthConnectRead.Asking.scope).assertCountEquals(0)
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { emptySet() }
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        assertEquals(1, h.registry.launches.size)
        assertEquals(emptyList<Throwable>(), h.errors)
    }

    /**
     * An answer can also arrive after the sandbox was asked for but before it is on. The sample row ends what the
     * other rows had waiting as it is tapped: a late grants answer asks for nothing, and a pick that was abandoned
     * for the sandbox is no longer waited for.
     */
    @Test
    fun theSampleRowEndsWhatTheOtherRowsHadWaitingBeforeTheSandboxIsEvenOn() {
        declareHealthConnectPermissions()
        val h = Harness()
        val grants = CompletableDeferred<Set<String>>()
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { grants.await() }
        val flows = GooseSourceFlows()
        var sampleAsked = 0
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides h.registryOwner) {
                GooseTheme {
                    // A sandbox that is slow to start: the tap is recorded and nothing else changes.
                    val sources = gooseLiveSources(h.backend, onOpenStrap = {}, onTrySampleData = { sampleAsked++ }, flows = flows)
                    Column { for (row in sources) Text(row.title, Modifier.testTag(GOOSE_SOURCE_TAG_PREFIX + row.id.name).clickable(onClick = row.onOpen)) }
                }
            }
        }
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        assertEquals(GooseHealthConnectRead.Asking, flows.healthConnect)
        source(GooseSourceId.SampleData).performClick()
        compose.waitForIdle()
        assertEquals(1, sampleAsked)
        assertFalse("the sandbox is not on yet", h.sampleOn)
        assertEquals(GooseHealthConnectRead.Idle, flows.healthConnect)
        compose.runOnIdle { grants.complete(emptySet()) }
        compose.waitForIdle()
        assertEquals(emptyList<RecordingRegistry.Launch>(), h.registry.launches)
        assertEquals(emptyList<Throwable>(), h.errors)
        assertEquals(0, h.healthConnectReads)

        source(GooseSourceId.ImportArchive).performClick()
        compose.waitForIdle()
        val pick = h.registry.launches.single()
        assertTrue(flows.pickerUp)
        source(GooseSourceId.SampleData).performClick()
        compose.waitForIdle()
        assertFalse(flows.pickerUp)
        compose.runOnIdle { h.registry.dispatchResult(pick.requestCode, Uri.parse("content://files/abandoned.zip")) }
        compose.waitForIdle()
        assertEquals("the abandoned pick is not imported", emptyList<Uri>(), h.imported)
        assertEquals(emptyList<Pair<Uri, Boolean>>(), h.restored)
        assertFalse(flows.pickerUp)
        assertEquals(GooseArchiveStep.Idle, h.backend.archive.step)
    }

    @Test
    fun skipLeavesAtOnceEvenWhileASourceIsInFlightAndTheLateAnswerAsksForNothing() {
        declareHealthConnectPermissions()
        val h = returningUserWithData()
        val grants = CompletableDeferred<Set<String>>()
        HealthConnectSyncCoordinator.grantedPermissionsOverride = { grants.await() }
        launch(h)
        consent().performClick()
        source(GooseSourceId.HealthConnect).performClick()
        compose.waitForIdle()
        assertOnSetup()
        skip().performClick()
        compose.waitForIdle()
        assertNoSetup()
        assertShell(SHELL_LIVE)
        compose.runOnIdle { grants.complete(emptySet()) }
        compose.waitForIdle()
        assertEquals("the row left the screen: its late answer opens no dialog", emptyList<RecordingRegistry.Launch>(), h.registry.launches)
        assertEquals(emptyList<Throwable>(), h.errors)
    }

    @Test
    fun setupIsHeldOnlyWhileASourceIsInFlightAndNeverAgainstSkipOrTheSandbox() {
        for (routed in GooseArrival.entries) for (sample in listOf(false, true)) for (inFlight in listOf(false, true)) for (leaving in listOf(false, true)) {
            val held = inFlight && !sample && !leaving
            assertEquals(
                "routed=$routed sample=$sample inFlight=$inFlight leaving=$leaving",
                if (held) GooseArrival.Setup else routed,
                gooseArrivalHolding(routed, sampleActive = sample, sourceInFlight = inFlight, leaving = leaving),
            )
        }
        // What counts as in flight: a tap still being answered, a question on screen, work under way.
        assertEquals(listOf(GooseHealthConnectRead.Asking, GooseHealthConnectRead.Reading), GooseHealthConnectRead.entries.filter { it.inFlight })
        val uri = Uri.parse("content://files/x")
        val steps = listOf(
            GooseArchiveStep.Idle to false, GooseArchiveStep.Picking to true, GooseArchiveStep.ConfirmReplace(uri, 1) to true,
            GooseArchiveStep.Working(restoring = true) to true, GooseArchiveStep.Working(restoring = false) to true,
            GooseArchiveStep.Restored to true, GooseArchiveStep.TooLarge(uri, 1) to true,
            GooseArchiveStep.RestoreFailed(gooseRestoreFailure("x")) to true, GooseArchiveStep.Imported to false, GooseArchiveStep.ImportFailed to false,
        )
        for ((step, inFlight) in steps) assertEquals("$step", inFlight, step.inFlight)
        val flows = GooseSourceFlows()
        assertFalse(flows.inFlight)
        flows.pickerUp = true
        assertTrue(flows.inFlight)
        // Negative control: without the hold, accepting the terms alone opens the shell with the picker still open.
        assertEquals(GooseArrival.Live, gooseArrival(consentAccepted = true, onboardingCompleted = true, LocalDataPresence.HasData(hasDailyHistory = true), sampleActive = false))
    }

    /** A recreated activity (a rotation behind the file picker) still has Setup, and its launcher, for the answer. */
    @Test
    fun aRecreatedActivityStillTakesThePickMadeWhileReacceptingTerms() {
        val h = returningUserWithData()
        val file = Uri.parse("content://files/export.zip")
        val restoration = launchRestorable(h)
        consent().performClick()
        source(GooseSourceId.ImportArchive).performClick()
        compose.waitForIdle()
        val pick = h.registry.launches.single()

        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertOnSetup()
        assertNoShell()
        var delivered = false
        compose.runOnIdle { delivered = h.registry.dispatchResult(pick.requestCode, file) }
        compose.waitForIdle()
        assertTrue(delivered)
        assertEquals(listOf(file), h.imported)
        assertEquals("the picker was opened once", 1, h.registry.launches.size)
        assertShell(SHELL_LIVE)
        // Only an open system screen is kept across a recreation: a state with nothing owed is saved as idle.
        val saved = with(GooseSourceFlows.Saver) { SaverScope { true }.save(GooseSourceFlows()) }
        assertEquals(listOf(false, false), saved)
    }

    /** The examiner's `probePickTouch`: two touches 50 ms apart open the picker once. */
    @Test
    fun twoQuickTouchesOnImportArchiveOpenThePickerOnce() {
        val h = Harness()
        launch(h)
        consent().performClick()
        source(GooseSourceId.ImportArchive).performTouchInput {
            click()
            advanceEventTime(50)
            click()
        }
        compose.waitForIdle()
        assertEquals(1, h.registry.launches.size)
        assertEquals("one tap, one consent write", 1, h.prefs.commits)
    }

    /** The examiner's `probePickerDoubleAndCancel`: two clicks in one frame open it once, and a cancel frees the row. */
    @Test
    fun twoClicksInOneFrameOpenThePickerOnceAndACancelFreesTheRow() {
        val h = Harness()
        launch(h)
        consent().performClick()
        val click = source(GooseSourceId.ImportArchive).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnIdle {
            click()
            click()
        }
        compose.waitForIdle()
        assertEquals(1, h.registry.launches.size)

        // Cancelled: nothing is imported or restored, and the row takes a tap again.
        compose.runOnIdle { h.registry.dispatchResult(h.registry.launches.single().requestCode, null as Uri?) }
        compose.waitForIdle()
        assertTrue(h.restored.isEmpty() && h.imported.isEmpty())
        assertOnSetup()
        source(GooseSourceId.ImportArchive).performClick()
        compose.waitForIdle()
        assertEquals(2, h.registry.launches.size)
    }

    @Test
    fun theArchiveRowTakesNoTapWhileTheFileIsBeingToldApart() {
        val h = Harness()
        val classifying = CompletableDeferred<Boolean>()
        h.classifying = classifying
        val first = Uri.parse("content://files/first")
        launch(h)
        consent().performClick()
        source(GooseSourceId.ImportArchive).performClick()
        compose.waitForIdle()
        val pick = h.registry.launches.single()
        compose.runOnIdle { h.registry.dispatchResult(pick.requestCode, first) }
        compose.waitForIdle()

        // Still being told apart: the row is busy, so taps open nothing.
        repeat(2) { source(GooseSourceId.ImportArchive).performClick() }
        compose.waitForIdle()
        assertEquals(1, h.registry.launches.size)
        compose.runOnIdle { classifying.complete(true) }
        compose.waitForIdle()
        compose.onNodeWithText(GooseArchiveCopy.REPLACE_TITLE).assertIsDisplayed()
        compose.onNodeWithText(GooseArchiveCopy.REPLACE).performClick()
        compose.waitForIdle()
        assertEquals(listOf(first to false), h.restored)
        assertEquals(emptyList<Uri>(), h.imported)
        assertEquals(emptyList<Throwable>(), h.errors)
    }

    private fun pickABackup(h: Harness): Uri {
        val backup = Uri.parse("content://files/goose-backup")
        h.pickedIsBackup = true
        launch(h)
        consent().performClick()
        source(GooseSourceId.ImportArchive).performClick()
        compose.waitForIdle()
        compose.runOnIdle { h.registry.dispatchResult(h.registry.launches.single().requestCode, backup) }
        compose.waitForIdle()
        compose.onNodeWithText(GooseArchiveCopy.REPLACE_TITLE).assertIsDisplayed()
        return backup
    }

    /** The examiner's `probeRestoreTouch`: two touches 50 ms apart on Replace restore once. */
    @Test
    fun twoQuickTouchesOnReplaceRestoreOnce() {
        val h = Harness()
        val backup = pickABackup(h)
        compose.onNodeWithText(GooseArchiveCopy.REPLACE).performTouchInput {
            click()
            advanceEventTime(50)
            click()
        }
        compose.waitForIdle()
        assertEquals(listOf(backup to false), h.restored)
        compose.onNodeWithText(GooseArchiveCopy.RESTORED_TITLE).assertIsDisplayed()
    }

    /** The examiner's `probeDoubleReplace`: the same Replace click delivered twice in one frame restores once. */
    @Test
    fun replaceDeliveredTwiceInOneFrameRestoresOnce() {
        val h = Harness()
        val backup = pickABackup(h)
        val replace = semanticsClick(GooseArchiveCopy.REPLACE)
        val cancel = semanticsClick(GooseArchiveCopy.CANCEL)
        compose.runOnIdle {
            replace()
            replace()
            // The question was used up by the first click: a Cancel behind it has nothing left to close.
            cancel()
        }
        compose.waitForIdle()
        assertEquals(listOf(backup to false), h.restored)
        compose.onNodeWithText(GooseArchiveCopy.RESTORED_TITLE).assertIsDisplayed()
    }

    @Test
    fun restoreAnywayDeliveredTwiceInOneFrameRestoresOnce() {
        val h = Harness()
        h.restoreResult = DataBackup.ImportResult.TooLarge("too large", 1L)
        val backup = pickABackup(h)
        compose.onNodeWithText(GooseArchiveCopy.REPLACE).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(GooseArchiveCopy.TOO_LARGE).assertIsDisplayed()
        h.restoreResult = DataBackup.ImportResult.NeedsRestart()
        val anyway = semanticsClick(GooseArchiveCopy.RESTORE_ANYWAY)
        compose.runOnIdle {
            anyway()
            anyway()
        }
        compose.waitForIdle()
        assertEquals("one restore per question", listOf(backup to false, backup to true), h.restored)
        compose.onNodeWithText(GooseArchiveCopy.RESTORED_TITLE).assertIsDisplayed()
    }

    // ---- Negative controls on write/request instrumentation -----------------------------------------------------

    /** Negative control: the instruments see a preference write, a SQLite write and a request raised without a tap. */
    @Test
    fun negativeControl_everyDetectorSeesTheWriteOrRequestItGuardsAgainst() {
        val database = seedDatabase()
        val prefs = RecordingPrefs(NoopPrefs.of(app))
        val before = storesOnDisk()
        assertTrue("the probe database is on disk", before.keys.any { it.endsWith(PROBE_DB) })

        assertTrue(prefs.edit().putBoolean("noop.probe", true).commit())
        assertEquals(1, prefs.writes)
        val afterPrefs = storesOnDisk()
        assertNotEquals("a preference write changes the stores on disk", before, afterPrefs)

        app.openOrCreateDatabase(PROBE_DB, Context.MODE_PRIVATE, null).use { it.execSQL("INSERT INTO probe VALUES (2)") }
        assertTrue(database.isFile)
        assertNotEquals("one inserted row changes the stores on disk", afterPrefs, storesOnDisk())

        // The anti-pattern KS-13 bans: a screen that asks as it appears.
        val registry = RecordingRegistry()
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                GooseTheme {
                    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
                    LaunchedEffect(Unit) { launcher.launch(blePermissions()) }
                    Text("Asks on arrival")
                }
            }
        }
        compose.waitForIdle()
        assertEquals("a request raised without a tap is counted", 1, registry.launches.size)
    }

    private companion object {
        const val SHELL_LIVE = "Shell on live data"
        const val SHELL_SAMPLE = "Shell on sample data"
        const val STUB_PAGE = "Stub page "
        const val ON_TODAY = STUB_PAGE + "Today"
        const val ON_MORE = STUB_PAGE + "More"
        const val TO_MORE_TAG = "stub_open_more"
        const val TO_JOURNAL_TAG = "stub_open_journal"
        const val TO_TRENDS_TAG = "stub_open_trends"
        const val PROFILE_PREFS = ProfileStore.PREFS
        const val PROBE_DB = "arrival-probe.db"
    }
}
