package com.noop.ui.strain

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.format.GooseStrapState
import com.noop.data.NamedWeekRange
import com.noop.data.NamedWeekSources
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.WorkoutRow
import com.noop.data.week
import com.noop.data.readNamedWeekSources
import com.noop.data.weekReadIsCurrent
import com.noop.data.withCoreMeans
import com.noop.domain.GooseSessionClocks
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.biohack.DoseWeekHost
import com.noop.ui.presenter.rememberGooseSnapshotKeyInputs
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate
import java.time.ZoneId

/**
 * Strain for one day: the figure, the days before it, the zones and the sessions it is made of, and the day as a line. The twin of
 * `StrainAndWorkoutsScreen.swift`.
 *
 * It works nothing out. What it shows comes from the core ([StrainDay]), and which word stands for what is missing from [StrainWords].
 * Each read belongs to one day, so nothing of another day ever stands under this date.
 *
 * A way out that nobody listens to has no chevron. [substances] is the route of the page "Nights after doses", which stands behind this
 * one.
 */
@Composable
fun StrainDayScreen(
    selectedDate: LocalDate,
    substances: Boolean,
    onSelectDate: (LocalDate) -> Unit,
    @Suppress("UNUSED_PARAMETER") onOpenSubstancesWeek: (LocalDate) -> Unit,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit = {},
    onOpenTimeline: (LocalDate) -> Unit,
    @Suppress("UNUSED_PARAMETER") onOpenMetric: (GooseMetricKey, LocalDate) -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
    onOpenCalendar: () -> Unit = {},
    onOpenLiveWorkout: (() -> Unit)? = null,
    onOpenDoses: (() -> Unit)? = null,
    onOpenAllSessions: ((newest: WorkoutRow) -> Unit)? = null,
    onOpenLiveHeartRate: (() -> Unit)? = null,
    onOpenProfile: (() -> Unit)? = null,
) {
    if (substances) {
        NightsAfterDoses(selectedDate, viewModel, onSelectDate, onBack, onOpenDoseDetail, onOpenBodyLoadPk)
        return
    }
    val context = LocalContext.current
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val journal by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val running by viewModel.activeWorkout.collectAsStateWithLifecycle()
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    var tries by remember { mutableIntStateOf(0) }
    val reading = remember(resumes, revision, selectedDate, tries) { GooseSessionClocks.current().capture() }
    val zone = reading.zone
    val today = reading.logicalDay

    var read by remember(selectedDate, revision, zone) { mutableStateOf<RecoveryRead<StrainDay>>(RecoveryRead.Loading) }
    LaunchedEffect(selectedDate, revision, journal, workouts, reading, tries) {
        if (read is RecoveryRead.NotLoaded) read = RecoveryRead.Loading
        read = RecoveryRead.at(reading, revision) {
            StrainDay.read(context, selectedDate, today, zone) { viewModel.readWorkoutHistory() }
        }
    }

    val strap = LocalGooseStrapNow.current
    StrainContent(
        page = StrainPage(
            day = selectedDate, today = today, now = reading.epochSec, zone = zone, read = read, strap = strap,
            isPaired = (strap?.state ?: GooseStrapState.NonePaired) != GooseStrapState.NonePaired, running = running?.sport?.name,
            miles = remember(resumes) { UnitPrefs.distanceSystem(context) } == UnitSystem.IMPERIAL,
        ),
        actions = StrainActions(
            back = onBack, select = onSelectDate, openCalendar = onOpenCalendar, retry = { tries++ }, addSession = onAddPastActivity,
            openSession = onOpenWorkout, openLive = onOpenLiveWorkout, openDoses = onOpenDoses, openAll = onOpenAllSessions,
            openTimeline = { onOpenTimeline(selectedDate) }, openLiveHeartRate = onOpenLiveHeartRate, openProfile = onOpenProfile,
        ),
        likelySession = { ActivityConfirmation(viewModel, selectedDate, "sheet", matchDate = true) },
    )
}

/** The week of doses and the nights after them, which has its route here until its own lane moves it. */
@Composable
private fun NightsAfterDoses(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onSelectDate: (LocalDate) -> Unit,
    onBack: () -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
) {
    val context = LocalContext.current
    val visitZone = rememberSaveable { GooseSessionClocks.current().zone.id }
    val inputs = rememberGooseSnapshotKeyInputs(viewModel).copy(zoneId = visitZone)
    val stored by viewModel.workouts.collectAsStateWithLifecycle()
    val workouts = remember(stored) { strainDayWorkouts(stored) }
    val zone = remember(visitZone) { ZoneId.of(visitZone) }
    var reading by remember(zone) { mutableStateOf(GooseSessionClocks.current().capture(zone)) }
    val today = reading.logicalDay
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { reading = GooseSessionClocks.current().capture(zone) }
    val range = remember(selectedDate, zone) { NamedWeekRange.containing(selectedDate, zone) }
    val owner = LocalLifecycleOwner.current
    var sources by remember(range, inputs, reading) { mutableStateOf<NamedWeekSources?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(owner, range, inputs, reading, retry) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val loaded = readNamedWeekSources(context, range, today, true, reading)
            if (inputs.weekReadIsCurrent()) sources = loaded
        }
    }
    val built = remember(range, reading, sources, workouts) {
        sources?.takeIf { it.reading == reading }?.week(range, workouts)
    }
    // The page stands at once; the averages follow from the core.
    val week by produceState(built, built, inputs) {
        value = built
        val updated = built?.withCoreMeans()
        if (inputs.weekReadIsCurrent()) value = updated
    }
    DoseWeekHost(
        sources, week, range, selectedDate, today, inputs, onSelectDate, onBack, onOpenDoseDetail, onOpenBodyLoadPk, onRetry = { retry++ },
    )
}
