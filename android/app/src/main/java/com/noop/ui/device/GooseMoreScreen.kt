package com.noop.ui.device

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BuildIdentity
import com.noop.CrashLog
import com.noop.alarm.SmartAlarmStore
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.count
import com.noop.biohack.format.crashLogs
import com.noop.biohack.format.strapRow
import com.noop.biohack.format.trials
import com.noop.biohack.format.version
import com.noop.biohack.format.wake
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.data.BackupSyncPrefs
import com.noop.data.GooseStoreGateway
import com.noop.data.JournalStore
import com.noop.domain.GooseSessionClocks
import com.noop.prefs.NotifPrefs
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.StrapStatusChrome
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSettingsPage
import com.noop.ui.designsystem.components.GooseSettingsSection
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.presenter.SupplyReads
import com.noop.ui.presenter.ToolsAndMorePresenter
import com.noop.ui.recovery.RecoveryDay
import com.noop.ui.recovery.RecoveryScoring
import com.noop.ui.recovery.RecoveryWords
import com.noop.ui.resolveCalibrationStatusForDay
import com.noop.ui.sleep.GooseSleepPlannerLogic
import com.noop.ui.today.TodayAnswer
import com.noop.ui.today.rememberVitalsSource
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/** How things stand on the pages behind More. */
@Immutable
internal data class MoreReads(
    val ecg: TodayAnswer<Int> = TodayAnswer.Loading,
    /** The age of the last week that has one. */
    val healthspan: TodayAnswer<Double?> = TodayAnswer.Loading,
    /** The day of the last blood test. */
    val lastDraw: TodayAnswer<LocalDate?> = TodayAnswer.Loading,
    val trials: TodayAnswer<Trials> = TodayAnswer.Loading,
    val crash: TodayAnswer<CrashLog> = TodayAnswer.Loading,
    /** How many vitals stand in their usual range today, as the Health monitor judges them. */
    val vitals: TodayAnswer<String?> = TodayAnswer.Known(null),
    val compounds: TodayAnswer<Int> = TodayAnswer.Loading,
) {
    data class Trials(val running: Int, val startingLater: Int)
}

/** What the phone keeps in its settings. It is changed on the pages behind this one, so it is read again when the page comes back. */
@Immutable
internal data class MoreSettings(
    val wristAlerts: String? = null,
    /** Null until the user has set it. A time that nobody chose is not shown as theirs. */
    val wake: LocalTime? = null,
    val backup: String = "None",
)

/** The notification master alone cannot say that the independent wake alarm is off. */
internal fun wristAlertStatus(context: android.content.Context): String? =
    "On".takeIf { !inSample() && NotifPrefs.getBool(context, NotifPrefs.MASTER, false) }

/**
 * Every place More opens. [onTrySampleData] is there in the user's own app and [onExitSampleData] while sample data shows: the switch
 * Sample data calls them. [onOpenAllCompounds] is null until there is a way to that page, and its row is then left out.
 *
 * [onOpenDevices], [onOpenBehaviours], [onOpenStrainHistory] and [onOpenSleep] have no row on More any more. They go when the shell
 * stops giving them.
 */
class GooseMoreActions(
    val onOpenDataSources: () -> Unit,
    val onOpenDevices: () -> Unit = {},
    val onOpenStrapHub: () -> Unit,
    val onOpenSleepPlanner: () -> Unit,
    val onOpenWristAlerts: () -> Unit,
    val onOpenLocalBackup: () -> Unit,
    val onOpenProfile: () -> Unit,
    val onOpenHealthMonitor: () -> Unit,
    val onOpenBehaviours: () -> Unit = {},
    val onOpenBloodworkVault: () -> Unit,
    val onOpenLab: () -> Unit,
    val onOpenHealthspan: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenAbout: () -> Unit,
    val onTrySampleData: (() -> Unit)? = null,
    val onExitSampleData: (() -> Unit)? = null,
    val onOpenEcg: (() -> Unit)? = null,
    val onOpenDiagnostics: (() -> Unit)? = null,
    val onOpenStrainHistory: (() -> Unit)? = null,
    val onOpenSleep: (() -> Unit)? = null,
    val onOpenAllCompounds: (() -> Unit)? = null,
)

/**
 * More: the way to every page that is not one of the other three tabs, each with how things stand there. The twin of
 * `MoreScreen.swift`.
 *
 * Sample data is turned on and off here and nowhere else. The chip "Sample data" of every page leads to this switch.
 */
@Composable
fun GooseMoreScreen(
    viewModel: AppViewModel,
    actions: GooseMoreActions,
    listState: LazyListState = rememberLazyListState(),
    sampleActive: Boolean = false,
    strapChromeOverride: StrapStatusChrome? = null,
) {
    val context = LocalContext.current
    val isSample = sampleActive || inSample()
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    val app = context.applicationContext
    val revision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val journal by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val coreRevision by JournalStore.coreDataRevisions.collectAsStateWithLifecycle()
    val clock = GooseSessionClocks.current().capture()
    val today = clock.logicalDay
    val zone = clock.zone
    val source = rememberVitalsSource()
    val reads by key(isSample, source, today, zone, revision) {
        produceState(MoreReads(vitals = TodayAnswer.Loading), journal, coreRevision, resumes) {
            value = withContext(clock.element()) {
                val base = async { ToolsAndMorePresenter.loadMore(app, viewModel, today) }
                val vitals = async(Dispatchers.IO) {
                    if (!source.canRead || source.sample != isSample) return@async TodayAnswer.Failed
                    runCatchingCancellable {
                        GooseStoreGateway.openCoreReadBlocking(app)
                        val reader = CoreReaderState.readerScopeToken()
                        val day = RecoveryDay.read(app, today, viewModel::resolveCalibrationStatusForDay)
                        val summary = if (day.isSettled) RecoveryWords.vitalsInRange(day, RecoveryScoring.read(app, today)) else null
                        check(reader == CoreReaderState.readerScopeToken())
                        summary
                    }.fold({ TodayAnswer.Known(it) }, { TodayAnswer.Failed })
                }
                val compounds = async(Dispatchers.IO) {
                    runCatchingCancellable { SupplyReads.compounds(app, zone).compounds.size }
                        .fold({ TodayAnswer.Known(it) }, { TodayAnswer.Failed })
                }
                base.await().copy(vitals = vitals.await(), compounds = compounds.await())
            }
        }
    }
    val settings = remember(resumes, isSample, today, zone) {
        if (isSample && !inSample()) return@remember MoreSettings()
        val alarm = SmartAlarmStore.from(context)
        MoreSettings(
            wristAlerts = if (isSample) null else wristAlertStatus(context),
            // The phone rings at the end of the window. The time that was set is where it starts.
            wake = if (alarm.wakeTimeChosen) {
                GooseSleepPlannerLogic.tonight(context, clock.epochMs, zone).deadline.minusMinutes(alarm.windowMinutes.toLong()).toLocalTime()
            } else {
                null
            },
            backup = if (isSample) "None" else BackupSyncPrefs.lastBackupMs(context).let { ms ->
                if (ms <= 0L) "None" else GooseFormatter.dateTime(ms / 1_000L, zone, today = today)
            },
        )
    }
    val observed by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val chrome = strapChromeOverride ?: observed
    val strapNow = LocalGooseStrapNow.current
    GooseMorePage(
        // The strap of whoever's data shows. In the sample it is the sample person's, which has no link.
        strap = if (isSample) GooseStrapState.NotConnected else chrome.state(sample = false),
        synced = if (isSample || chrome.isSyncRead) {
            GooseFormatter.synced((if (isSample) strapNow?.syncedAt else chrome.syncAtForStatus)?.takeIf { it > 0L }, clock.epochSec, zone)
        } else {
            null
        },
        reads = reads, settings = settings, version = BuildIdentity.displayVersion, today = today, isSample = isSample, actions = actions,
        // The state says where the tap leads: Bluetooth that is off is not put right on the Strap page.
        openStrap = if (isSample || strapNow == null) actions.onOpenStrapHub else strapNow.open,
        listState = listState,
    )
}

/** The page over what was read. [synced] is null while nobody has looked up when the strap last synced. */
@Composable
internal fun GooseMorePage(
    strap: GooseStrapState,
    synced: String?,
    reads: MoreReads,
    settings: MoreSettings,
    version: String,
    today: LocalDate,
    isSample: Boolean,
    actions: GooseMoreActions,
    openStrap: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
) = GooseSettingsPage(
    header = GooseHeader(title = "More"),
    hasDock = true,
    listState = listState,
    modifier = Modifier.testTag("screen.more"),
    sections = listOf(
        GooseSettingsSection("Strap and alerts") {
            Row("Strap", "more.strap", link(GooseFormatter.strapRow(strap.text, synced.takeUnless { strap == GooseStrapState.NonePaired })), openStrap)
            // Both act on the user's strap, and the sample person has none.
            if (isSample) {
                NotInSample("Wrist alerts")
                NotInSample("ECG recordings")
            } else {
                if (strap == GooseStrapState.NonePaired) {
                    Row("Wrist alerts", "more.wristAlerts", link("Reminders on this phone"), actions.onOpenWristAlerts)
                } else {
                    Row("Wrist alerts", "more.wristAlerts", GooseRowKind.Link(settings.wristAlerts), actions.onOpenWristAlerts)
                }
                actions.onOpenEcg?.let { open -> Row("ECG recordings", "more.ecg", kind(reads.ecg) { link(if (it == 0) "None" else GooseFormatter.count(it)) }, open) }
            }
        },
        GooseSettingsSection("Body") {
            Row("Health monitor", "more.healthMonitor", kind(reads.vitals) { GooseRowKind.Link(it) }, actions.onOpenHealthMonitor)
            Row(
                "Healthspan", "more.healthspan",
                kind(reads.healthspan) { age -> if (age == null) link("None") else GooseRowKind.Link(readout = GooseFormatter.healthspanAge(age)) },
                actions.onOpenHealthspan,
            )
            Row("Sleep planner", "more.sleepPlanner", GooseRowKind.Link(settings.wake?.let { GooseFormatter.wake(it.hour * 60 + it.minute) }), actions.onOpenSleepPlanner)
        },
        GooseSettingsSection("Lab") {
            Row("Blood markers", "more.bloodMarkers", kind(reads.lastDraw) { link(if (it == null) "None" else GooseFormatter.shortDate(it, today)) }, actions.onOpenBloodworkVault)
            Row("Trials", "more.trials", kind(reads.trials) { link(GooseFormatter.trials(it.running, it.startingLater)) }, actions.onOpenLab)
            actions.onOpenAllCompounds?.let { open ->
                Row("All compounds", "more.allCompounds", kind(reads.compounds) { link(GooseFormatter.count(it)) }, open)
            }
        },
        GooseSettingsSection("Your data") {
            if (isSample) {
                NotInSample("Backup")
                NotInSample("Data sources")
            } else {
                Row("Backup", "more.backup", link(settings.backup), actions.onOpenLocalBackup)
                Row("Data sources", "more.dataSources", GooseRowKind.Link(), actions.onOpenDataSources)
            }
            SampleData(isSample, actions)
        },
        GooseSettingsSection("App") {
            Row("Settings", "more.settings", link("Units, display, privacy"), actions.onOpenSettings)
            Row("Profile", "more.profile", link("On this phone only"), actions.onOpenProfile)
            if (isSample) {
                NotInSample("Diagnostics")
            } else {
                actions.onOpenDiagnostics?.let { open ->
                    Row(
                        "Diagnostics", "more.diagnostics",
                        kind(reads.crash) {
                            when (it) {
                                CrashLog.None -> link(GooseFormatter.crashLogs(0))
                                is CrashLog.Text -> link(GooseFormatter.crashLogs(1))
                                // Goose did crash, and what was written about it cannot be read.
                                CrashLog.Unreadable -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
                            }
                        },
                        open,
                    )
                }
            }
            Row("About", "more.about", link(GooseFormatter.version(version)), actions.onOpenAbout)
        },
    ),
)

/** The one switch. Without a way to the other side it stands still. */
@Composable
private fun SampleData(isOn: Boolean, actions: GooseMoreActions) {
    val turn = if (isOn) actions.onExitSampleData else actions.onTrySampleData
    GooseListRow(
        title = "Sample data", kind = GooseRowKind.Toggle(isOn) { turn?.invoke() }, modifier = Modifier.testTag("more.demo"),
        detail = "Turn off to go back to your own data".takeIf { isOn }, enabled = turn != null,
    )
}

@Composable
private fun Row(title: String, tag: String, kind: GooseRowKind, open: () -> Unit) =
    GooseListRow(title = title, kind = kind, modifier = Modifier.testTag(tag), open = open)

@Composable
private fun NotInSample(title: String) = GooseListRow(title = title, kind = GooseRowKind.NotYet(NOT_IN_SAMPLE))

private fun link(word: String) = GooseRowKind.Link(word)

/** A bar while it is read, and a dash when it could not be. The page behind it opens all the same. */
private fun <Value> kind(answer: TodayAnswer<Value>, known: (Value) -> GooseRowKind): GooseRowKind = when (answer) {
    TodayAnswer.Loading -> GooseRowKind.Value(GooseShown.Loading)
    TodayAnswer.Failed -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
    is TodayAnswer.Known -> known(answer.found)
}

internal fun healthspanDoorVisible(featureEnabled: Boolean, hasStoredWeeks: Boolean): Boolean =
    featureEnabled || hasStoredWeeks
