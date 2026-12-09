package com.noop.ui.device

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.ui.res.stringResource
import com.noop.R
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.ProtocolState
import com.noop.biohack.TrialRecord
import com.noop.core.CoreAgeLess
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.prefs.UnitPrefs
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.goals.CoreGoalsBridge
import com.noop.ui.goals.goalsOnCourse
import com.noop.ui.healthspan.HealthspanCopy
import com.noop.ui.sleep.GooseSleepPlannerLogic
import android.content.Context
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.UnitFormatter
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private val PROFILE_SEX_OPTIONS: List<Pair<String, String>> = listOf("male" to "Male", "female" to "Female", "nonbinary" to "Other")

internal data class MoreStrapStatusSlice(
    val connected: Boolean,
    val scanning: Boolean,
    val batteryPctRounded: Int?,
    val linkState: String,
)

internal fun formatMoreStrapSubtitle(slice: MoreStrapStatusSlice): String = when {
    slice.connected && slice.batteryPctRounded != null ->
        "Connected · ${slice.batteryPctRounded}% · ${slice.linkState}"
    slice.connected -> "Connected · ${slice.linkState}"
    slice.scanning -> "Scanning · Connect or sync strap"
    else -> "Offline · Connect or sync strap"
}

/**
 * The primary everyday choices on [GooseSettingsScreen]. `GooseZeroConfigSettingsTest` holds the page to five
 * focused choices (hard ceiling twelve): units, the clock, heart rate zones and sleep need are inferred, the profile
 * has its own page (More › Profile), integrations and data live in their own sections, and the strap gates live in
 * [DiagnosticsScreen].
 */
enum class GoosePrimarySettingId {
    SILLY_GOOSE,
    DISPLAY_APPEARANCE,
    REST_MODE,
    SMART_ALARM,
    BACKGROUND_AND_ALERTS,
}

/** More's live subtitles, read off the main thread; a row keeps its plain words until its read lands or if it fails. */
internal data class MoreLive(
    val tonight: GooseSleepPlannerLogic.Tonight? = null,
    val goals: Pair<Int, Int>? = null,
    val healthspan: CoreAgeLess.Week? = null,
    val healthspanBuilding: Boolean = false,
    val trial: TrialRecord? = null,
    val lastPanel: LocalDate? = null,
)

private suspend fun readMoreLive(context: Context): MoreLive = withContext(Dispatchers.IO) {
    val store = runCatchingCancellable { BiohackStoreProvider.get(context) }.getOrNull()
    val ageless = runCatchingCancellable { CoreAgeLess.snapshot(context) }.getOrNull()
    MoreLive(
        tonight = runCatchingCancellable { GooseSleepPlannerLogic.tonight(context, System.currentTimeMillis()) }.getOrNull(),
        goals = runCatchingCancellable { CoreGoalsBridge(context).snapshot()?.let(::goalsOnCourse) }.getOrNull(),
        healthspan = ageless?.weeks?.lastOrNull(),
        healthspanBuilding = ageless != null && ageless.weeks.isEmpty(),
        trial = store?.let { runCatchingCancellable { it.activeTrial() }.getOrNull() },
        lastPanel = store?.let { s ->
            runCatchingCancellable { s.listBiomarkerPanels().mapNotNull { runCatching { LocalDate.parse(it.date) }.getOrNull() }.maxOrNull() }.getOrNull()
        },
    )
}

/** `1 experiment running · baseline · day 9 of 14` (no phase while active): the trial's phase and its own day count. */
internal fun labSubtitle(trial: TrialRecord?): String {
    if (trial == null) return "Structured experiments · none running"
    val p = trial.protocol
    val (phase, day, of) = when (trial.state) {
        ProtocolState.BASELINE_GATE -> Triple("baseline", trial.baselineObservations.size, p.baselineDaysRequired)
        ProtocolState.ACTIVE_STACK -> Triple("active", trial.activeObservations.size, p.activeDaysRequired)
        ProtocolState.WASHOUT -> Triple("washout", trial.washoutObservations.size, p.washoutDays)
        else -> return "1 experiment · ${trial.state.label.lowercase()}"
    }
    // `running` already says active; only the baseline and washout phases need naming (B-17).
    val phaseClause = if (trial.state == ProtocolState.ACTIVE_STACK) "" else " · $phase"
    return "1 experiment running$phaseClause · day ${(day + 1).coerceAtMost(of)} of $of"
}

/**
 * The More tab (DESIGN-SPEC-R5 §7.1): four hairline groups of doors, each row with a live subtitle. Plan & progress,
 * lab & records, strap & data, and you.
 */
@Composable
fun GooseMoreScreen(
    viewModel: AppViewModel,
    onOpenSleepPlanner: () -> Unit,
    onOpenGoals: () -> Unit,
    onOpenHealthspan: () -> Unit,
    onOpenLab: () -> Unit,
    onOpenJournal: () -> Unit,
    onOpenBloodworkVault: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenLocalBackup: () -> Unit,
    onOpenProfile: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
) {
    val context = LocalContext.current
    val dates = rememberGooseDateFormats()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val live by produceState(MoreLive(), context, coreRevision) { value = readMoreLive(context.applicationContext) }
    val initialStrap = remember(viewModel) {
        viewModel.live.value.let { l -> MoreStrapStatusSlice(l.connected, l.scanning, l.batteryPct?.roundToInt(), l.linkState) }
    }
    val strap by remember(viewModel) {
        viewModel.live.map { l -> MoreStrapStatusSlice(l.connected, l.scanning, l.batteryPct?.roundToInt(), l.linkState) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialStrap)

    val planner = live.tonight?.let { t ->
        "Bed by ${dates.time(t.bedBy.toLocalTime())} · " + if (t.phoneAlarmOn) "alarm by ${dates.time(t.deadline.toLocalTime())}" else "no phone alarm"
    } ?: "Bed-by, wake window and the strap alarm"
    val goals = live.goals?.let { (on, started) ->
        if (started == 0) stringResource(R.string.goals_not_started_yet) else "$on " + stringResource(R.string.goals_of_on_course, started)
    } ?: "Period and long-term goals"
    val healthspan = live.healthspan?.let { w ->
        listOfNotNull("${HealthspanCopy.one(w.age)} y", w.pace?.let { "pace ${HealthspanCopy.two(it)}×" }).joinToString(" · ")
    } ?: if (live.healthspanBuilding) "Building · needs a full week" else "Pace of aging & rhythm"

    val groups = listOf(
        "Plan & progress" to listOf(
            Triple("Sleep planner", planner, onOpenSleepPlanner),
            Triple(stringResource(R.string.forge_goals_more_title), goals, onOpenGoals),
            Triple(stringResource(R.string.healthspan_title), healthspan, onOpenHealthspan),
        ),
        "Lab & records" to listOf(
            Triple("N-of-1 Lab", labSubtitle(live.trial), onOpenLab),
            Triple("Journal", "Behaviours and their effects", onOpenJournal),
            Triple("Bloodwork", live.lastPanel?.let { "Last panel ${dates.dayMonth(it)}" } ?: "No panel yet · labs and optimal bands", onOpenBloodworkVault),
        ),
        "Strap & data" to listOf(
            Triple("Strap Hub", formatMoreStrapSubtitle(strap), onOpenStrapHub),
            Triple("Local Backup", "Export and import", onOpenLocalBackup),
        ),
        "You" to listOf(
            Triple("Profile", "Body, cycle tracking", onOpenProfile),
            Triple("Settings", "Alerts, display, data sources & broadcast", onOpenSettings),
            Triple("About", "What’s new · licences", onOpenAbout),
        ),
    )
    GoosePageShell(showHeader = false, reserveBottomDock = true, listState = listState) {
        groups.forEachIndexed { g, (title, rows) ->
            item(key = title) {
                GooseSection(title = title, showBottomRule = g < groups.lastIndex) {
                    rows.forEachIndexed { i, (rowTitle, subtitle, open) ->
                        if (i > 0) GooseHairlineDivider()
                        GooseRecordRow(title = rowTitle, subtitle = subtitle, onClick = open)
                    }
                }
            }
        }
    }
}

/** More › Profile: the body the scores are built on (sex, birth date, height, weight) and cycle tracking. */
@Composable
fun GooseProfileScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    var prefsRevision by remember { mutableIntStateOf(0) }
    var showDobPicker by remember { mutableStateOf(false) }
    val profile = remember(context) { ProfileStore.from(context) }
    val unitSystem = remember(context, prefsRevision) { UnitPrefs.system(context) }
    val cycleTracking by viewModel.cycleTrackingEnabled.collectAsStateWithLifecycle()
    GoosePageShell(title = "Profile", subtitle = "Body, cycle tracking", onBack = onBack) {
        item(key = "body") {
            key(prefsRevision) {
                ProfileSettings(profile = profile, unitSystem = unitSystem, onPickDob = { showDobPicker = true }) { block ->
                    block()
                    prefsRevision++
                }
            }
        }
        item(key = "cycle") {
            GooseSection(title = "Cycle", showBottomRule = false) {
                GooseSwitchRow(
                    title = "Cycle tracking",
                    subtitle = "Cycle phase from your skin temperature, on this phone · awareness only",
                    checked = cycleTracking,
                    onCheckedChange = viewModel::setCycleTrackingEnabled,
                )
            }
        }
    }
    if (showDobPicker) {
        BirthdayDateModal(
            currentMillis = profile.dateOfBirthMillis,
            onPick = { ms ->
                profile.dateOfBirthMillis = ms
                prefsRevision++
            },
            onDismiss = { showDobPicker = false },
        )
    }
}

/** Sex, date of birth, height and weight. Heart rate maximum is the core's: a setting, measured in workouts, or the age formula. */
@Composable
internal fun ProfileSettings(profile: ProfileStore, unitSystem: UnitSystem, onPickDob: () -> Unit, onMutate: (() -> Unit) -> Unit) {
    val imperial = unitSystem == UnitSystem.IMPERIAL
    val dates = rememberGooseDateFormats()
    // The core's own HRmax and where it came from, the yardstick every Strain is scored against. Memory only; the
    // collected flow recomposes this row when the off-main refresh lands.
    ProfileStore.resolvedHrMax.collectAsStateWithLifecycle().value
    val hrMax = profile.hrMaxResolved
    val hrMaxFrom = when (hrMax.source) {
        "override" -> "your setting"
        "measured" -> "measured in workouts"
        "gellish" -> "from your age"
        else -> "default"
    }
    GooseSection(title = "Body", trailingDoor = "Max heart rate ${hrMax.bpm} · $hrMaxFrom") {
        Text("Sex", style = GooseType.RowTitle)
        GooseUnderlineTabs(items = PROFILE_SEX_OPTIONS, selected = profile.sex, onSelect = { tag -> if (tag != profile.sex) onMutate { profile.sex = tag } })
        GooseKeyValueRow(
            key = "Date of birth",
            value = dates.dayMonthYear(Instant.ofEpochMilli(profile.dateOfBirthMillis).atZone(ZoneId.systemDefault()).toLocalDate()),
            delta = "Age ${profile.age}",
            onClick = onPickDob,
            expanded = false,
        )
        GooseStepperRow(
            title = "Height",
            subtitle = null,
            valueText = if (imperial) UnitFormatter.cmToFeetInches(profile.heightCm).let { (ft, inch) -> "$ft′ $inch″" } else String.format(Locale.US, "%.0f cm", profile.heightCm),
            onDecrement = {
                onMutate {
                    if (imperial) profile.heightCm = (UnitFormatter.cmToInches(profile.heightCm).roundToInt() - 1) * UnitFormatter.CENTIMETERS_PER_INCH
                    else profile.heightCm -= 1.0
                }
            },
            onIncrement = {
                onMutate {
                    if (imperial) profile.heightCm = (UnitFormatter.cmToInches(profile.heightCm).roundToInt() + 1) * UnitFormatter.CENTIMETERS_PER_INCH
                    else profile.heightCm += 1.0
                }
            },
        )
        GooseHairlineDivider()
        // A manual change takes the weight over from Health Connect.
        fun nudgeWeight(direction: Double) = onMutate {
            profile.manualWeightOverride = true
            profile.useHealthConnectWeight = false
            if (imperial) profile.weightKg = (UnitFormatter.kgToPounds(profile.weightKg) + direction) / UnitFormatter.POUNDS_PER_KILOGRAM
            else profile.weightKg += direction * 0.5
        }
        GooseStepperRow(
            title = "Weight",
            subtitle = if (profile.useHealthConnectWeight) {
                profile.healthConnectWeightDay?.let { "From Health Connect ($it) · editable" } ?: "From Health Connect · editable"
            } else {
                "Units and the clock follow your phone"
            },
            valueText = if (imperial) String.format(Locale.US, "%.0f lb", UnitFormatter.kgToPounds(profile.weightKg)) else String.format(Locale.US, "%.1f kg", profile.weightKg),
            onDecrement = { nudgeWeight(-1.0) },
            onIncrement = { nudgeWeight(1.0) },
        )
    }
}

/** The date of birth picker: no future dates, and the picked UTC day is stored as that day in the phone's zone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BirthdayDateModal(currentMillis: Long, onPick: (Long) -> Unit, onDismiss: () -> Unit) {
    val utc = ZoneOffset.UTC
    val local = ZoneId.systemDefault()
    val state = rememberDatePickerState(
        initialSelectedDateMillis = Instant.ofEpochMilli(currentMillis).atZone(local).toLocalDate().atStartOfDay(utc).toInstant().toEpochMilli(),
        yearRange = 1900..LocalDate.now().year,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= System.currentTimeMillis()
        },
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            GooseTextDoor(text = "Save", onClick = {
                state.selectedDateMillis?.let { ms -> onPick(Instant.ofEpochMilli(ms).atZone(utc).toLocalDate().atStartOfDay(local).toInstant().toEpochMilli()) }
                onDismiss()
            })
        },
        dismissButton = { GooseTextDoor(text = "Cancel", onClick = onDismiss) },
    ) {
        DatePicker(state = state)
    }
}
