package com.noop.ui.device

import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.NoopApplication
import com.noop.biohack.JournalStart
import com.noop.core.CoreBiohack
import com.noop.core.CoreStoreLatch
import com.noop.core.RestoreWayOut
import com.noop.corebridge.DataAndRecoveryAdapter
import com.noop.corebridge.RecoveryKind
import com.noop.corebridge.RecoverySnapshot
import com.noop.corebridge.SetupAction
import com.noop.corebridge.SetupAdapter
import com.noop.corebridge.SetupDecision
import com.noop.corebridge.SetupQuery
import com.noop.corebridge.admits
import com.noop.data.GooseStoreGateway
import com.noop.prefs.NoopPrefs
import com.noop.sample.inSample
import com.noop.ui.AppChangelog
import com.noop.ui.GooseShellEntry
import com.noop.ui.GooseShellStart
import com.noop.ui.LocalDataPresence
import com.noop.ui.LockedPage
import com.noop.ui.LockedPageIntent
import com.noop.ui.RecoveryRead
import com.noop.ui.SetupPageIntent
import com.noop.ui.TermsPageIntent
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where a start of the app lands. */
internal enum class GooseArrival {
    /** The stores have not answered yet: the bare canvas, never Setup. */
    Hold,

    /** The stores could not be read: say so, never Setup. */
    Unavailable,
    Setup,
    Live,
}

/**
 * The one rule for where the app opens. The sample sandbox is the shell on sample data, whatever is on record.
 * A core store that could not be opened ([storeUnavailable]: every open failed for 10 s, `CoreStoreAvailability`) says
 * so, to everyone outside the sandbox. Nobody goes in before this start knows whether the dose journal opens
 * ([journalStart]). Someone who accepted the current terms and finished Setup then goes straight in, without waiting on
 * the other stores. Anyone else waits for them: no answer yet holds on the canvas, an unreadable store says
 * so, and only a real answer can show Setup, which it does when the current terms are not accepted, or the stores are
 * verified empty and Setup was never finished. Stores that hold data, with consent on record, open the shell.
 * The sample's own process ([sampleProcess]) goes straight in once its store is open: the sample person has no Setup, and
 * nothing done there can accept the terms for the user.
 */
internal fun gooseArrival(
    consentAccepted: Boolean,
    onboardingCompleted: Boolean,
    presence: LocalDataPresence,
    sampleActive: Boolean,
    storeUnavailable: Boolean = false,
    /** What this start has found out about the dose journal ([com.noop.biohack.BiohackStoreProvider.journalStart]). */
    journalStart: JournalStart = JournalStart.Known,
    sampleProcess: Boolean = false,
): GooseArrival = when {
    sampleActive -> GooseArrival.Live
    storeUnavailable -> GooseArrival.Unavailable
    sampleProcess -> GooseArrival.Live
    // Not known is not "fine": somebody past Setup would go straight to the app and read the journal before anybody
    // knew whether it opens. The canvas holds instead, for as long as it takes, and says so after [GOOSE_ARRIVAL_SLOW_MS].
    journalStart == JournalStart.Asking -> GooseArrival.Hold
    // Waiting would never end: a restore failed and both stores stay closed until the next start.
    journalStart == JournalStart.NoAnswer -> GooseArrival.Unavailable
    consentAccepted && onboardingCompleted -> GooseArrival.Live
    presence is LocalDataPresence.Loading || (consentAccepted && presence is LocalDataPresence.ConsentRequired) -> GooseArrival.Hold
    presence is LocalDataPresence.Unavailable -> GooseArrival.Unavailable
    !consentAccepted -> GooseArrival.Setup
    presence is LocalDataPresence.VerifiedEmpty -> GooseArrival.Setup
    else -> GooseArrival.Live
}

/**
 * Where the gate stands once [routed] by [gooseArrival] meets what Setup is in the middle of. Setup's rows own the
 * file picker, the permission dialog, the restore's questions and the answers all of those owe. So while a source
 * picked there is still in flight Setup stays up, whatever the rule says by then: accepting the terms may be all it
 * needed to open the shell, and a restore changes what the stores answer while it runs. The rule applies again when
 * that is over. Skip and the strap row are the wearer leaving ([leaving]) and go at once, and so does the sandbox.
 */
internal fun gooseArrivalHolding(
    routed: GooseArrival,
    sampleActive: Boolean,
    sourceInFlight: Boolean,
    leaving: Boolean,
): GooseArrival = if (sourceInFlight && !sampleActive && !leaving) GooseArrival.Setup else routed

/**
 * Consent and Setup completion as this process knows them: read once from [prefs], and changed only by a synchronous
 * write that reached disk. A failed write leaves both the record and this state as they were.
 */
@Stable
internal class GooseArrivalState(
    private val prefs: SharedPreferences,
    val termsVersion: String = Terms.CURRENT_VERSION,
    private val changelogVersion: String = AppChangelog.CURRENT_VERSION,
    private val now: () -> Instant = Instant::now,
) {
    var consentAccepted by mutableStateOf(NoopPrefs.consentAccepted(prefs, termsVersion))
        private set
    var onboarded by mutableStateOf(NoopPrefs.onboardingCompleted(prefs))
        private set

    /** Records consent to [termsVersion] now. False means it is not on disk and nothing may go ahead. */
    fun acceptConsent(): Boolean {
        if (!consentAccepted) consentAccepted = NoopPrefs.commitConsent(prefs, termsVersion, now())
        return consentAccepted
    }

    /** Marks Setup finished. False means it is not on disk and the app stays on Setup. */
    fun completeSetup(): Boolean {
        if (!onboarded) onboarded = NoopPrefs.commitOnboardingCompleted(prefs, changelogVersion)
        return onboarded
    }
}

internal const val GOOSE_ARRIVAL_HOLD_TAG = "goose_arrival_hold"

/** How long the canvas stays bare while the stores answer, before it says what it is waiting for. */
internal const val GOOSE_ARRIVAL_SLOW_MS = 1_500L
internal const val GOOSE_STORE_UNAVAILABLE_TAG = "goose_store_unavailable"
internal const val GOOSE_SAMPLE_EXIT_TAG = "goose_sample_exit"

/** The card that stands in place of the app while the dose journal does not open ([JournalHoldPage]). */
internal const val GOOSE_JOURNAL_CARD_TAG = "goose_journal_card"

/** The arrival states' own words, so the copy is checked as it is shown. */
internal object GooseArrivalCopy {
    const val EXIT_SAMPLE = "Exit sample data"
    const val UNAVAILABLE_TITLE = "Your data can’t be opened"
    const val UNAVAILABLE_BODY = "The store on this phone did not open. Nothing was changed or removed."
    const val RESTART = "Restart Goose"
    const val OPENING = "Opening your data"
    val all = listOf(EXIT_SAMPLE, UNAVAILABLE_TITLE, UNAVAILABLE_BODY, RESTART, OPENING)
}

/**
 * What a start of the app shows, by [gooseArrival]: the canvas while the stores answer, the unavailable state, Setup,
 * or the shell handed to [live]. Inside the sample sandbox the shell opens on Today and
 * holds outside links; leaving it rebuilds the shell on live data.
 * Setup is held while one of its sources is in flight ([gooseArrivalHolding]). While the dose journal does not open
 * ([journalHold]) its page stands here, with the ways out, and so does the page of a restore that stopped half way
 * ([restoreHold]). While [storeUnavailable] the unavailable
 * state replaces the shell too; once the store opens it goes, and the shell is back with no tap.
 *
 * In the sample's own process (`SampleActivity`) the shell is the live one, on the live code, so its entry does not say
 * that it is a sample. The shell itself marks every page. A page that stands here in its place has the way out
 * ([onExitSample]) under it.
 */
@Composable
internal fun GooseArrivalGate(
    state: GooseArrivalState,
    presence: LocalDataPresence,
    sampleActive: Boolean,
    backend: GooseSourceBackend,
    storeUnavailable: Boolean = false,
    /** What this start has found out about the dose journal ([com.noop.biohack.BiohackStoreProvider.journalStart]). */
    journalStart: JournalStart = JournalStart.Known,
    journalHold: CoreBiohack.JournalHoldWire? = null,
    /** A restore stopped half way and both stores stay closed ([com.noop.core.RestoreWayOut]). */
    restoreHold: CoreBiohack.RestoreHoldWire? = null,
    onRetry: (suspend (Long) -> Boolean)? = null,
    onEnterSample: () -> Unit,
    onExitSample: () -> Unit,
    live: @Composable (GooseShellEntry) -> Unit,
) {
    // CoreStoreRestartSurface owns the replacement. Drop all app content beneath it.
    val latch by CoreStoreLatch.process.state.collectAsState()
    if (latch != CoreStoreLatch.State.Open && restoreHold == null) return
    val sampleProcess = inSample()
    val session = rememberEntrySession()
    // Picker state and the consent draft must never cross a version or store change.
    val setupFlows = key(state.termsVersion, session.generation) {
        rememberSaveable(saver = GooseSourceFlows.Saver) { GooseSourceFlows() }
    }
    var leaving by remember(session) { mutableStateOf(false) }
    // A concrete hold outranks both an in-flight picker and a completed setup.
    val blocked = storeUnavailable || restoreHold != null || journalHold != null || journalStart == JournalStart.NoAnswer ||
        (!sampleActive && !sampleProcess && presence is LocalDataPresence.Unavailable)
    val arrival = if (blocked) GooseArrival.Unavailable else gooseArrivalHolding(
        routed = gooseArrival(
            state.consentAccepted, state.onboarded, presence, sampleActive,
            storeUnavailable = storeUnavailable,
            sampleProcess = sampleProcess,
            journalStart = journalStart,
        ),
        sampleActive = sampleActive, sourceInFlight = setupFlows.inFlight || backend.archive.holdsSetup, leaving = leaving,
    )
    var start by key(session.generation) { rememberSaveable { mutableStateOf(GooseShellStart.Today) } }
    // Stores that already hold data, with consent on record, are past Setup. Recording it keeps the release notes
    // away from someone who has only just arrived.
    LaunchedEffect(arrival, sampleActive, session) {
        if (arrival == GooseArrival.Live && !sampleActive && !sampleProcess && state.consentAccepted &&
            session.live() && !backend.sampleActive()
        ) state.completeSetup()
    }
    val page = @Composable {
        when (arrival) {
            GooseArrival.Hold -> GooseArrivalHold()
            GooseArrival.Unavailable -> when {
                // Before the others: it is why neither store opens, and it has the way out for both.
                restoreHold != null -> key(restoreHold) {
                    val heldSession = rememberEntrySession()
                    RestoreHoldPage(restoreHold, backend.scope, onRestart = {
                        if (heldSession.current() && RestoreWayOut.hold.value == restoreHold) backend.restart()
                    })
                }
                // The strap's store first: without it the journal's ways out cannot run either. Its page also stands for a
                // start in which nobody can find out about the journal: that one has no hold, and so no card.
                journalHold != null && !storeUnavailable -> JournalHoldPage(journalHold, backend.scope)
                else -> GooseStoreUnavailable(
                    onRestart = backend.restart,
                    onRetry = onRetry?.takeIf {
                        !sampleProcess && !sampleActive && journalHold == null && journalStart != JournalStart.NoAnswer
                    },
                )
            }
            GooseArrival.Setup -> key(state.termsVersion, session.generation) {
                GooseSetup(
                    state = state, backend = backend, flows = setupFlows,
                    onOpenStrap = {
                        start = GooseShellStart.Pairing
                        leaving = true
                    },
                    onSkipped = { leaving = true },
                    onEnterSample = onEnterSample,
                )
            }
            // Keyed on the sandbox: entering or leaving it builds a fresh shell, so no live page or sheet carries over.
            GooseArrival.Live -> key(sampleActive) {
                val entry = GooseShellEntry(
                    sampleActive = sampleActive,
                    start = if (sampleActive) GooseShellStart.Today else start,
                    holdLinks = sampleActive || !state.consentAccepted,
                    onEnterSample = onEnterSample,
                    onExitSample = onExitSample,
                )
                live(entry)
            }
        }
    }
    GooseTheme {
        if (arrival != GooseArrival.Live && (sampleActive || sampleProcess)) GooseSampleWayOut(onExitSample, page) else page()
    }
}

/**
 * Setup with its taps wired. The three live rows and Skip go through one check: the box is checked, and the consent
 * is on disk. An unchecked box asks for it in place; a write that did not reach disk says so. Either way nothing is
 * saved beyond what reached disk, the app stays on Setup and no system dialog opens. The sample row skips the check
 * and writes nothing. [flows] is the rows' state, which the gate watches; [onSkipped] says Skip went through.
 */
@Composable
internal fun GooseSetup(
    state: GooseArrivalState,
    backend: GooseSourceBackend,
    flows: GooseSourceFlows,
    onOpenStrap: () -> Unit,
    onSkipped: () -> Unit,
    onEnterSample: () -> Unit,
) {
    val session = rememberEntrySession()
    var agreed by rememberSaveable { mutableStateOf(state.consentAccepted) }
    var notice by rememberSaveable { mutableStateOf<GooseSetupNotice?>(null) }
    var termsOpen by rememberSaveable { mutableStateOf(false) }

    fun decision(action: SetupAction): SetupDecision {
        if (!session.live() || backend.sampleActive() || com.noop.core.CoreStoreAvailability.processUnavailableNow() ||
            GooseStoreGateway.journalStartFlow().value == JournalStart.NoAnswer
        ) return SetupDecision.Refused
        return SetupAdapter.setup(SetupQuery(session.generation, state.termsVersion, state.consentAccepted,
            state.onboarded, agreed)).decision(action, session.generation, state.termsVersion)
    }

    fun withConsent(action: SetupAction, run: () -> Unit) {
        notice = when (decision(action)) {
            SetupDecision.Refused -> return
            SetupDecision.NeedsConsent -> GooseSetupNotice.ConsentNeeded
            SetupDecision.RecordConsent ->
                if (state.acceptConsent() && decision(action) == SetupDecision.Proceed) null else GooseSetupNotice.NotSaved
            SetupDecision.Proceed -> null
        }
        if (notice == null) run()
    }

    fun finishSetup(then: () -> Unit = {}) {
        if (decision(SetupAction.Complete) != SetupDecision.Proceed) return
        if (state.completeSetup()) then() else notice = GooseSetupNotice.NotSaved
    }

    fun leaveSetup(then: () -> Unit) {
        if (backend.archive.blocksLeaving) return
        finishSetup {
            backend.archive.cancel()
            flows.pickerUp = false
            then()
        }
    }

    val sources = gooseLiveSources(
        backend = backend,
        onOpenStrap = { leaveSetup(onOpenStrap) },
        onTrySampleData = { if (decision(SetupAction.Sample) == SetupDecision.Proceed) onEnterSample() },
        gate = { run -> withConsent(SetupAction.LiveSource, run) },
        onSourceLanded = { finishSetup() },
        fromSetup = true,
        flows = flows,
    )
    val page = setupPageRead(sources, state.termsVersion, agreed, notice, state.onboarded)
    SetupContent(page) { intent ->
        when (intent) {
            is SetupPageIntent.Check -> {
                agreed = intent.value
                if (agreed && notice == GooseSetupNotice.ConsentNeeded) notice = null
            }
            is SetupPageIntent.Open -> if (session.live()) {
                sources.singleOrNull { it.id.name == intent.id && it.enabled }?.onOpen?.invoke()
            }
            SetupPageIntent.Skip -> if (!backend.archive.blocksLeaving) {
                withConsent(SetupAction.Skip) { leaveSetup(onSkipped) }
            }
            SetupPageIntent.Terms -> termsOpen = true
        }
    }
    if (termsOpen) TermsContent(page) { intent ->
        when (intent) {
            TermsPageIntent.Close -> termsOpen = false
            TermsPageIntent.Accept -> withConsent(SetupAction.AcceptTerms) {
                agreed = true
                termsOpen = false
            }
        }
    }
}

/**
 * The stores have not answered yet. The bare canvas, so a quick answer shows nothing in between; if the answer is slow
 * the screen says what it is waiting for instead of sitting blank.
 */
@Composable
private fun GooseArrivalHold() {
    val tokens = GooseTheme.tokens
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(GOOSE_ARRIVAL_SLOW_MS)
        slow = true
    }
    Box(
        modifier = Modifier.fillMaxSize().background(tokens.surfaceCanvas).testTag(GOOSE_ARRIVAL_HOLD_TAG),
        contentAlignment = Alignment.Center,
    ) {
        if (slow) CoreText(GooseArrivalCopy.OPENING, size = 15, color = tokens.textPrimary,
            modifier = Modifier.background(tokens.raised, RoundedCornerShape(20.dp)).padding(GooseSpacing.S16)
                .semantics { liveRegion = LiveRegionMode.Polite })
    }
}

/**
 * [content] of the sample where no page with a header stands: while it opens, and when it does not. The way out is under it, and it
 * names the sample. Every page of the shell has the chip "Sample data" instead, which opens More, where the switch is.
 */
@Composable
internal fun GooseSampleWayOut(onExit: () -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().background(GooseTheme.tokens.page), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { content() }
        GooseButton(
            GooseArrivalCopy.EXIT_SAMPLE, GooseButtonKind.Quiet,
            Modifier.navigationBarsPadding().padding(bottom = GooseSpacing.S16).testTag(GOOSE_SAMPLE_EXIT_TAG), press = onExit,
        )
    }
}

/** A displayed offer expires on disposal, even if the same route is shown twice in one generation. */
internal class EntrySession(private val admission: com.noop.ProcessWriterAdmission?) {
    val generation = admission?.currentGeneration() ?: 0L
    private var attached = true
    fun detach() { attached = false }
    fun current() = attached && generation >= 0 && (admission == null || admission.isGenerationCurrent(generation))
    fun live() = current() && admission?.isSampleMode != true && !CoreStoreLatch.process.refusesWrites && RestoreWayOut.hold.value == null &&
        GooseStoreGateway.journalHoldFlow().value == null
}

@Composable
internal fun rememberEntrySession(): EntrySession {
    val admission = NoopApplication.writerAdmissionOrNull(LocalContext.current)
    val session = remember(admission, admission?.currentGeneration()) { EntrySession(admission) }
    DisposableEffect(session) { onDispose { session.detach() } }
    return session
}

@Composable
internal fun GooseStoreUnavailable(
    onRestart: () -> Unit,
    title: String = GooseArrivalCopy.UNAVAILABLE_TITLE,
    body: String = GooseArrivalCopy.UNAVAILABLE_BODY,
    onRetry: (suspend (Long) -> Boolean)? = null,
) {
    val session = rememberEntrySession()
    val scope = rememberCoroutineScope()
    var busy by remember(session) { mutableStateOf(false) }
    var failedAt by key(session.generation) { rememberSaveable { mutableStateOf<String?>(null) } }
    fun snapshot(kind: RecoveryKind) = RecoverySnapshot(session.generation, kind, busy)
    val lock = DataAndRecoveryAdapter.recoveryState(snapshot(RecoveryKind.Locked))
    val restart = DataAndRecoveryAdapter.recoveryState(snapshot(RecoveryKind.Restart))
    val content = RecoveryRead.Locked(title, body, GooseArrivalCopy.RESTART, onRetry != null, failedAt)
    Box(Modifier.fillMaxSize().background(GooseTheme.tokens.page).testTag(GOOSE_STORE_UNAVAILABLE_TAG)
        .verticalScroll(rememberScrollState()).padding(GooseSpacing.PageEdge), contentAlignment = Alignment.Center) {
        LockedPage(RecoveryRead(lock.generation, content, lock.canRetry && restart.canRestart)) { intent ->
            if (!session.current() || RestoreWayOut.hold.value != null || CoreStoreLatch.process.refusesWrites) {
                return@LockedPage
            }
            when (intent) {
                is LockedPageIntent.Restart -> if (intent.generation == restart.generation &&
                    restart.admits(snapshot(RecoveryKind.Restart))) {
                    busy = true
                    onRestart()
                }
                is LockedPageIntent.Retry -> if (onRetry != null && intent.generation == lock.generation &&
                    lock.admits(snapshot(RecoveryKind.Locked))) {
                    busy = true
                    failedAt = null
                    scope.launch {
                        try {
                            if (!session.live()) return@launch
                            val opened = com.noop.core.runCatchingCancellable { onRetry(lock.generation) }.getOrDefault(false)
                            if (!opened && session.live()) {
                                val clock = com.noop.domain.GooseSessionClocks.current().capture()
                                failedAt = clock.instant.atZone(clock.zone).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                            }
                        } finally {
                            busy = false
                        }
                    }
                }
            }
        }
    }
}

/** MainActivity owns the adoption job and supplies its actual state, including failures. */
@Composable
fun DataUpdateScreen(
    status: RecoveryRead.Status = RecoveryRead.Status.Working,
    onRetry: ((Long) -> Unit)? = null,
    onContinue: ((Long) -> Unit)? = null,
    onDiagnostics: (() -> Unit)? = null,
) {
    val session = rememberEntrySession()
    val busy = status == RecoveryRead.Status.Working
    val state = DataAndRecoveryAdapter.recoveryState(RecoverySnapshot(session.generation, RecoveryKind.Update, busy))
    var submitted by remember(session, status) { mutableStateOf(false) }
    val actionable = when (status) {
        RecoveryRead.Status.Paused, RecoveryRead.Status.Failed -> onRetry != null
        RecoveryRead.Status.Ready -> onContinue != null
        RecoveryRead.Status.Working -> false
    }
    val detail = when (status) {
        RecoveryRead.Status.Working -> "Goose will reopen when the update finishes."
        RecoveryRead.Status.Paused -> "Wait until your data is available, then try again."
        RecoveryRead.Status.Failed -> "Goose couldn’t finish moving your local data. Try again before continuing."
        RecoveryRead.Status.Ready -> "The local update finished."
    }
    val content = RecoveryRead.Update(status, detail, onDiagnostics != null)
    com.noop.ui.designsystem.components.GooseSettingsPage(
        header = com.noop.ui.designsystem.components.GooseHeader(title = "Goose"),
        sections = emptyList(),
        card = {
            com.noop.ui.UpdatePage(RecoveryRead(state.generation, content, actionable && !submitted)) { intent ->
                if (!session.live() || intent.generation != state.generation || busy || submitted) return@UpdatePage
                when (intent.action) {
                    com.noop.ui.UpdatePageIntent.Action.Retry -> {
                        submitted = true
                        onRetry?.invoke(intent.generation)
                    }
                    com.noop.ui.UpdatePageIntent.Action.Continue -> {
                        submitted = true
                        onContinue?.invoke(intent.generation)
                    }
                    com.noop.ui.UpdatePageIntent.Action.Diagnostics -> onDiagnostics?.invoke()
                }
            }
        },
    )
}

/** Only the latch host can establish that the same replacement is still waiting for restart. */
@Composable
internal fun RestartContent(title: String, detail: String, label: String, stillRequired: () -> Boolean, restart: () -> Unit) {
    val session = rememberEntrySession()
    var sent by remember(session) { mutableStateOf(false) }
    val read = DataAndRecoveryAdapter.recoveryState(RecoverySnapshot(session.generation, RecoveryKind.Restart, sent))
    val content = RecoveryRead.Restart(title, detail, label)
    com.noop.ui.RestartPage(RecoveryRead(read.generation, content, read.canRestart)) { intent ->
        if (session.current() && intent.generation == read.generation && stillRequired() &&
            read.admits(RecoverySnapshot(session.generation, RecoveryKind.Restart, sent))) {
            sent = true
            restart()
        }
    }
}
