package com.noop.ui.recovery

import com.noop.domain.GooseSessionClocks
import com.noop.corebridge.VitalsAdapter
import com.noop.ui.StressPage
import com.noop.ui.StressPageIntent
import com.noop.ui.StressRead
import com.noop.ui.VitalPoint
import com.noop.ui.VitalsScaffold
import com.noop.ui.today.rememberVitalsSource
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.NoopApplication
import com.noop.analytics.DaytimeStress
import com.noop.data.CoreReadNight
import com.noop.data.CoreStressDayModel
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.WorkoutRow
import com.noop.prefs.BiofeedbackPrefs
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.LocalGooseLandscapeFullScreenActive
import com.noop.ui.StressStateReducer
import com.noop.ui.StressUiState
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.CompositePlotSpec
import com.noop.ui.designsystem.RulerScale
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.presenter.PhysiologyPresenter
import com.noop.ui.today.GooseSampleSandbox
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

/** A selected logical day on the native 0–3 scale. Check-ins and linked records belong to live only. */
@Composable
fun StressScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenBreathe: () -> Unit,
    onOpenSleep: () -> Unit = {},
    onOpenWorkout: (WorkoutRow) -> Unit = {},
    onOpenLiveHr: (() -> Unit)? = null,
) {
    val listState = rememberLazyListState()
    if (LocalGooseLandscapeFullScreenActive.current) return
    val source = rememberVitalsSource()
    val context = LocalContext.current
    val zone = GooseSessionClocks.current().zone
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    var personal by remember(source) {
        mutableStateOf(VitalsAdapter.stressBaseline(source.sample || !source.canRead) { NoopPrefs.stressPersonalBaseline(context) })
    }
    val scope = rememberCoroutineScope()
    var preferenceFailed by remember(source) { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    key(source, selectedDate, zone, personal, revision, attempt) {
        val (start, end) = PhysiologyPresenter.logicalDayEpochBounds(selectedDate, zone)
        var night by remember { mutableStateOf<CoreReadNight?>(null) }
        var day by remember { mutableStateOf<CoreStressDayModel?>(null) }
        var loading by remember { mutableStateOf(true) }
        LaunchedEffect(Unit) {
            try {
                if (source.canRead) {
                    if (!source.sample) TrendsAndPhysiologyStore.openCoreRead(context)
                    day = TrendsAndPhysiologyStore.readStressDay(selectedDate.toString(), personal)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                day = null
            } finally {
                loading = false
            }
        }
        val measured = day
        val result = measured?.result
        if (source.canUseHardware) {
            LaunchedEffect(Unit) {
                val from = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
                night = TrendsAndPhysiologyStore.readNights(context, from, end)
                    .filter { it.endTs in start until end }.maxByOrNull { it.endTs - it.startTs }
            }
        }
        val mean = VitalsAdapter.stress(result?.dayMean)
        val note = when {
            loading -> "Reading stress…"
            !source.canRead -> "No stress readings in this session."
            measured == null -> "Stress could not be read."
            measured.dayMeanMissing != null -> "${measured.hoursScored} of ${measured.hoursNeeded} hours needed"
            mean == null -> stressContextLine(measured.result, measured.missingReason) ?: "Not measured"
            else -> measured.minutes?.let { "${it.total} min measured · ${it.high} min high" } ?: "Average while awake"
        }
        val scale = when (measured?.usesPersonalBaseline) {
            true -> " · Personal baseline"
            false -> " · Day-relative"
            null -> ""
        }
        val read = StressRead(
            source = (if (source.sample) "Sample · " else "") + selectedDate + scale,
            mean = mean,
            timeZone = zone,
            note = note,
            sample = source.sample, liveLink = onOpenLiveHr != null, retry = !loading && source.canRead && day == null,
        ).withDayTraces(result, start until end)
        VitalsScaffold("Stress", onBack, listState) {
            StressPage(read) { event ->
                when (event) {
                    StressPageIntent.Breathe -> onOpenBreathe()
                    StressPageIntent.Live -> onOpenLiveHr?.invoke()
                    StressPageIntent.Retry -> attempt++
                }
            }
            if (source.canUseHardware) {
                val generation = NoopApplication.writerAdmissionOrNull(context)?.currentGeneration()
                if (preferenceFailed) CoreText("Couldn’t save the stress setting. Try again.")
                val workouts by viewModel.workouts.collectAsStateWithLifecycle()
                val scored = StressStateReducer.reduce(loading, selectedDate, zone, measured) as? StressUiState.Scored
                StressNudgeDrawerBody(
                    Modifier.fillMaxWidth(), result, scored, rememberGooseDateFormats(), zone,
                    if (measured?.densityMode == "1hz") "1 Hz" else "Recorded samples",
                    night, workouts.filter { it.startTs in start until end }, personal,
                    onPersonalBaselineChanged = { enabled ->
                        if (generation != null) scope.launch {
                            val saved = NoopPrefs.setStressPersonalBaseline(context, enabled, generation)
                            preferenceFailed = !saved
                            if (saved) personal = enabled
                        }
                    },
                    onOpenBreathe = onOpenBreathe, onOpenSleep = onOpenSleep, onOpenWorkout = onOpenWorkout,
                )
            }
        }
    }
}

/** Both traces keep the same buckets. An activity mask rules out the score only. */
internal fun StressRead.withDayTraces(result: DaytimeStress.Result?, seconds: LongRange): StressRead {
    val points = result?.let { it.timeline.ifEmpty { it.hours } }.orEmpty().filter { it.startTs in seconds }
    return copy(
        levels = points.map { VitalPoint(it.startTs * 1000L, if (it.maskedForActivity) null else VitalsAdapter.stress(it.level)) },
        heart = listOf(points.map { VitalPoint(it.startTs * 1000L, it.meanHr?.takeIf { bpm -> bpm.isFinite() && bpm > 0 }) }),
    )
}

@Composable
private fun StressNudgeDrawerBody(
    modifier: Modifier,
    res: DaytimeStress.Result?,
    scored: StressUiState.Scored?,
    dates: GooseDateFormats,
    zone: ZoneId,
    loadedHrGrain: String,
    loadedNight: CoreReadNight?,
    dayWorkouts: List<WorkoutRow>,
    personalBaseline: Boolean,
    onPersonalBaselineChanged: (Boolean) -> Unit,
    onOpenBreathe: () -> Unit,
    onOpenSleep: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    var checkIn by remember { mutableStateOf(BiofeedbackPrefs.checkInEnabled(context)) }
    var quiet by remember { mutableStateOf(BiofeedbackPrefs.quietHoursEnabled(context)) }
    val window = remember { BiofeedbackPrefs.stressConfig(context) }
    fun hm(minute: Int) = dates.time(LocalTime.of(minute / 60 % 24, minute % 60))

    Column(
        modifier = modifier
            .padding(bottom = GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        if (res?.sustainedHigh == true) {
            GooseState(
                StateSpec(
                    kind = StateSpec.Kind.StatusBanner,
                    message = "Sustained high stress · ${res.sustainedRun}h · Slow exhales bring it down",
                    action = Action("nudge_open_breathe", "Open Breathe"),
                    status = StateSpec.Status.Warning,
                ),
            ) { onOpenBreathe() }
        }

        CoreText("Check-ins", size = 13, color = tokens.contentSecondary)
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
            Column(Modifier.fillMaxWidth()) {
                GooseRow(
                    RowSpec(
                        RowSpec.Mode.Standard,
                        "Stress check-in",
                        "Prompt when HRV dips while you are still",
                        accessory = RowSpec.Accessory.Switch(checkIn, Action("stress_checkin", "Stress check-in", selected = checkIn)),
                    ),
                    {},
                    {},
                ) {
                    val next = !checkIn
                    checkIn = next
                    if (!GooseSampleSandbox.isSampleActive(context)) BiofeedbackPrefs.setCheckInEnabled(context, next)
                }
                GooseRow(
                    RowSpec(
                        RowSpec.Mode.Standard,
                        "Check-in quiet hours",
                        "${hm(window.quietStartMinutes)}–\u2060${hm(window.quietEndMinutes)} · no check-ins",
                        accessory = RowSpec.Accessory.Switch(quiet, Action("stress_quiet", "Check-in quiet hours", enabled = checkIn, selected = quiet)),
                    ),
                    {},
                    {},
                ) {
                    if (checkIn) {
                        val next = !quiet
                        quiet = next
                        if (!GooseSampleSandbox.isSampleActive(context)) BiofeedbackPrefs.setQuietHoursEnabled(context, next)
                    }
                }
            }
        }

        CoreText("Scoring", size = 13, color = tokens.contentSecondary)
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
            GooseRow(
                RowSpec(
                    RowSpec.Mode.Standard,
                    "Personal baseline",
                    if (personalBaseline) "Use previous calm days when enough are recorded" else "Use the selected day’s calmest waking hours",
                    accessory = RowSpec.Accessory.Switch(personalBaseline, Action("stress_baseline", "Personal baseline", selected = personalBaseline)),
                ),
                {},
                {},
            ) { onPersonalBaselineChanged(!personalBaseline) }
        }

        if (loadedNight != null || dayWorkouts.isNotEmpty()) {
            CoreText("In this day", size = 13, color = tokens.contentSecondary)
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
                Column(Modifier.fillMaxWidth()) {
                    loadedNight?.let { night ->
                        GooseRow(
                            RowSpec(RowSpec.Mode.Standard, GooseGlossary.SLEEP, "to ${dates.time(night.endTs, zone)}", accessory = RowSpec.Accessory.Value(dates.time(night.startTs, zone))),
                            {},
                            {},
                        ) { onOpenSleep() }
                    }
                    dayWorkouts.forEach { workout ->
                        GooseRow(
                            RowSpec(
                                RowSpec.Mode.Standard,
                                workout.sport.replaceFirstChar { it.titlecase(Locale.US) },
                                "to ${dates.time(workout.endTs, zone)} · not scored for stress",
                                accessory = RowSpec.Accessory.Value(dates.time(workout.startTs, zone)),
                            ),
                            {},
                            {},
                        ) { onOpenWorkout(workout) }
                    }
                }
            }
        }

        if (res != null && scored != null) {
            CoreText("How stress is scored", size = 13, color = tokens.contentSecondary)
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
                Column(Modifier.fillMaxWidth()) {
                    GooseRow(
                        RowSpec(RowSpec.Mode.Compact, "Scored window", accessory = RowSpec.Accessory.Value("${dates.time(scored.windowStartTs, zone)} – ${dates.time(scored.windowEndTs, zone)}")),
                        {},
                        {},
                    ) {}
                    GooseRow(
                        RowSpec(RowSpec.Mode.Compact, "Signal", accessory = RowSpec.Accessory.Value(if (res.hrOnlyFallback) "Heart rate only" else "Heart rate and HRV")),
                        {},
                        {},
                    ) {}
                    GooseRow(
                        RowSpec(RowSpec.Mode.Compact, "Compared with", accessory = RowSpec.Accessory.Value(if (scored.day.usesPersonalBaseline) "Personal baseline" else "Same-day calm hours")),
                        {},
                        {},
                    ) {}
                    GooseRow(
                        RowSpec(RowSpec.Mode.Compact, "Activity masked", accessory = RowSpec.Accessory.Value("${res.activityMaskedHours} h")),
                        {},
                        {},
                    ) {}
                    GooseRow(
                        RowSpec(RowSpec.Mode.Compact, "Heart rate detail", accessory = RowSpec.Accessory.Value(loadedHrGrain)),
                        {},
                        {},
                    ) {}
                }
            }
        }
    }
}

/** The major's context line: why there is no score when the headline is `—`, else the sustained-high run. */
internal fun stressContextLine(res: DaytimeStress.Result, missingReason: String? = null): String? = when {
    res.dayMean == null && missingReason != null -> "No stress score · ${StressStateReducer.reasonWords(missingReason)}"
    res.dayMean == null && res.activityMaskedHours > 0 ->
        "No scored hours · ${res.activityMaskedHours}\u00A0h left out for activity · needs awake, still heart rate"
    res.dayMean == null -> "No scored hours · needs awake, still heart rate"
    res.sustainedHigh -> "High for ${res.sustainedRun}h in a row"
    else -> null
}

/**
 * The stress day as ONE composite (Door 3): the stress level (0–3, activity-masked hours are `null`, so the line
 * breaks and the hole is hatched) over the daytime exposure strip, with the workouts, meals and `Now` on one pill rail.
 */
internal fun stressDayCompositeSpec(
    points: List<DaytimeStress.HourPoint>,
    dayMean: Double?,
    dayStart: Long,
    dayEnd: Long,
    markers: List<PlotSpec.VerticalMarker>,
    zone: ZoneId,
    exposure: CompositeLaneSpec? = null,
): CompositePlotSpec {
    val samples = points.map { pt ->
        PlotSpec.Sample(pt.startTs * 1000L, if (pt.maskedForActivity) null else pt.level?.takeIf { it.isFinite() }, "stress", "/3")
    }
    val lanes = listOfNotNull(
        CompositeLaneSpec(
            id = "stress", kind = CompositeLaneSpec.Kind.Line, label = "Stress",
            series = listOf(CompositeLaneSpec.Series("stress", Signal.Strain, samples)), unit = "/3",
            values = 0.0..3.2, height = 96.dp,
        ),
        exposure,
    )
    return CompositePlotSpec(
        id = "stress_day_plot",
        domain = (dayStart * 1000L)..(dayEnd * 1000L),
        lanes = lanes,
        spoken = dayMean?.let { String.format(Locale.US, "Daytime stress mean %.1f out of 3", it) } ?: "Daytime stress timeline",
        scale = RulerScale.Hours36,
        markers = markers,
        zone = zone,
    )
}
