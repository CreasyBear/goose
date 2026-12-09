package com.noop.ui.recovery

import com.noop.data.WorkoutRow
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.noop.ui.BiofeedbackPrefs
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BuildConfig
import com.noop.analytics.DaytimeStress
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreStress
import com.noop.data.HrSample
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.ui.goose.DatasetKey
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.LocalGooseLandscapeFullScreenActive
import com.noop.ui.StressStateReducer
import com.noop.ui.StressUiState
import com.noop.ui.goose.TimedDatum
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sin

/** Daytime stress for one day: the 0–3 stress curve over heart rate, the day's figures, and the scoring choice. */
@Composable
fun StressScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenBreathe: () -> Unit,
    onOpenSleep: () -> Unit = {},
    onOpenWorkout: (com.noop.data.WorkoutRow) -> Unit = {},
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    var personalBaseline by remember { mutableStateOf(NoopPrefs.stressPersonalBaseline(context)) }
    var loadedDay by remember(selectedDate) { mutableStateOf<CoreStress.Day?>(null) }
    var loadedHr by remember(selectedDate) { mutableStateOf<List<TimedDatum>>(emptyList()) }
    var loadedHrGrain by remember(selectedDate) { mutableStateOf("5 min mean") }
    var loadedNight by remember(selectedDate) { mutableStateOf<CoreRead.Night?>(null) }
    var loading by remember(selectedDate) { mutableStateOf(true) }
    val zone = remember { ZoneId.systemDefault() }

    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter {
            Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate() == selectedDate
        }.sortedBy { it.startTs }
    }

    LaunchedEffect(selectedDate, personalBaseline, coreRevision) {
        loading = true
        val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
        withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val dayKey = selectedDate.toString()
            val nightFrom = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
            val mainNight = CoreRead.nights(nightFrom, dayEnd).maxByOrNull { it.endTs - it.startTs }
            val fineBuckets = runCatching {
                viewModel.repo.hrBucketsUnion(viewModel.activeStrapId, dayStart, dayEnd, 60L)
            }.getOrNull().orEmpty()
            val (hrData, grainTag) = if (fineBuckets.isNotEmpty()) {
                fineBuckets.map { TimedDatum(it.bucket, it.avgBpm) } to "1 min mean"
            } else {
                CoreRead.heartRate(dayStart, dayEnd).map { TimedDatum(it.ts, it.bpm) } to "5 min mean"
            }
            val coreDay = if (CoreReaderState.coreAvailable) {
                CoreStress.day(day = dayKey, personalBaseline = personalBaseline)
            } else {
                val hr = CoreRead.heartRate(dayStart, dayEnd)
                if (hr.isEmpty()) null else {
                    val tzOffsetSec = zone.rules.getOffset(Instant.ofEpochSecond(dayStart)).totalSeconds.toLong()
                    val res = DaytimeStress.analyze(
                        hr = hr.map { HrSample(deviceId = viewModel.activeStrapId, ts = it.ts, bpm = it.bpm.roundToInt()) },
                        rr = emptyList(),
                        tzOffsetSeconds = tzOffsetSec,
                        includeTimeline = true,
                    )
                    CoreStress.Day(
                        result = res,
                        usesPersonalBaseline = false,
                        windowStartTs = selectedDate.atTime(DaytimeStress.wakingStartHour, 0).atZone(zone).toEpochSecond(),
                        windowEndTs = selectedDate.atTime(DaytimeStress.wakingEndHour, 0).atZone(zone).toEpochSecond(),
                        windowSource = "fallback",
                        densityMode = "1hz",
                    )
                }
            }
            val hasPoints = coreDay != null && (coreDay.result.hours.isNotEmpty() || coreDay.result.timeline.isNotEmpty())
            loadedDay = if (hasPoints) {
                coreDay
            } else if (BuildConfig.ENABLE_DEMO && !viewModel.live.value.connected) {
                buildSyntheticDemoStressDay(selectedDate, zone, viewModel, personalBaseline)
            } else {
                coreDay
            }
            loadedHr = hrData
            loadedHrGrain = grainTag
            loadedNight = mainNight
        }
        loading = false
    }

    val state = remember(loading, selectedDate, zone, loadedDay) {
        StressStateReducer.reduce(
            loading = loading,
            date = selectedDate,
            zone = zone,
            stressDay = loadedDay,
        )
    }
    val listState = rememberLazyListState()
    if (LocalGooseLandscapeFullScreenActive.current) return

    val dates = rememberGooseDateFormats()
    val scored = state as? StressUiState.Scored
    val res = scored?.day?.result
    val series = remember(scored, loadedHr, coreRevision, personalBaseline, dates) {
        if (scored == null) null else stressDaySeries(
            key = DatasetKey(viewModel.activeStrapId.ifBlank { "core" }, "stress_hr_day:$personalBaseline", selectedDate.toString(), zone.id, coreRevision),
            date = selectedDate, zone = zone, dates = dates,
            stress = (if (scored.day.result.timeline.isNotEmpty()) scored.day.result.timeline else scored.day.result.hours).sortedBy { it.startTs },
            hr = loadedHr,
        )
    }
    GoosePageShell(
        title = GooseGlossary.DAYTIME_STRESS, subtitle = formatGrammarDay(selectedDate), onBack = onBack, listState = listState,
        major = {
            GooseMajorInstrument(
                kicker = GooseGlossary.DAYTIME_STRESS,
                value = res?.dayMean?.let { String.format(Locale.US, "%.1f", it) } ?: "—",
                unit = "/ 3".takeIf { res?.dayMean != null },
                comparison = res?.peak?.level?.let { String.format(Locale.US, "Peak %.1f", it) },
                contextLine = res?.let(::stressContextLine),
                plot = { plot ->
                    when {
                        series != null -> GooseScrubbableChart(
                            series = series, modifier = plot, showRangeStrip = false,
                            customReadoutFor = { _, point -> stressReadout(point, series, dates, zone) },
                        )
                        state is StressUiState.Empty -> GooseEmptyState(
                            title = "No daytime stress samples", reason = "Nothing recorded on ${formatGrammarDay(selectedDate)}",
                            actionLabel = "Breathe", onAction = onOpenBreathe, modifier = plot,
                        )
                        else -> Box(plot, contentAlignment = Alignment.CenterStart) {
                            Text("Reading…", style = GooseType.Caption.copy(color = GooseTheme.tokens.contentTertiary))
                        }
                    }
                },
            )
        },
    ) {
        if (res != null && scored != null) {
            item(key = "stress_figures") {
                GooseStatStrip(
                    listOf(
                        GooseStatCell("Average", res.dayMean?.let { String.format(Locale.US, "%.1f", it) } ?: "—"),
                        GooseStatCell("Peak", res.peak?.level?.let { String.format(Locale.US, "%.1f", it) } ?: "—"),
                        GooseStatCell("High stress", stressHighMinutesText(res)),
                    ),
                    showTopRule = false,
                )
            }
            if (res.sustainedHigh) item(key = "stress_prompt") {
                GooseStatusStrip(
                    title = "Sustained high stress · ${res.sustainedRun}h", detail = "Slow exhales bring it down",
                    dotColor = tokens.signalWarning, actionLabel = "Breathe", onAction = onOpenBreathe,
                )
            }
            if (loadedNight != null || dayWorkouts.isNotEmpty()) item(key = "stress_day_events") {
                GooseSection(title = "In this day") {
                    loadedNight?.let { night ->
                        GooseRecordRow(
                            title = GooseGlossary.SLEEP, timeText = dates.time(night.startTs, zone),
                            subtitle = "to ${dates.time(night.endTs, zone)}", onClick = onOpenSleep,
                        )
                        GooseHairlineDivider()
                    }
                    dayWorkouts.forEach { workout ->
                        GooseRecordRow(
                            title = workout.sport.replaceFirstChar { it.titlecase(Locale.US) }, timeText = dates.time(workout.startTs, zone),
                            subtitle = "to ${dates.time(workout.endTs, zone)} · not scored for stress", onClick = { onOpenWorkout(workout) },
                        )
                        GooseHairlineDivider()
                    }
                }
            }
            item(key = "stress_method") {
                MethodWorkingDisclosure(
                    GooseMethodWorking(
                        summary = "Stress is scored from heart rate and HRV while you are awake and still.",
                        rows = listOf(
                            "Scored window" to "${dates.time(scored.windowStartTs, zone)} – ${dates.time(scored.windowEndTs, zone)}" +
                                if (scored.isSleepAnchored) " · from your sleep" else " · default waking hours",
                            "Signal" to if (res.hrOnlyFallback) "Heart rate only" else "Heart rate and HRV",
                            "Compared with" to if (scored.day.usesPersonalBaseline) "Your multi-day calm baseline" else "Today's calmest waking hours",
                            "Hours left out for activity" to "${res.activityMaskedHours}",
                            "Heart rate detail" to loadedHrGrain,
                        ),
                    ),
                )
            }
        }
        item(key = "stress_check_ins") {
            // The check-in is a prompt on this phone; whether the strap also buzzes lives in Wrist alerts (R5-02 B5).
            var checkIn by remember { mutableStateOf(BiofeedbackPrefs.checkInEnabled(context)) }
            var quiet by remember { mutableStateOf(BiofeedbackPrefs.quietHoursEnabled(context)) }
            val window = remember { BiofeedbackPrefs.stressConfig(context) }
            fun hm(minute: Int) = dates.time(java.time.LocalTime.of(minute / 60 % 24, minute % 60))
            GooseSection(title = "Check-ins") {
                GooseSwitchRow(
                    title = "Stress check-in",
                    subtitle = "A prompt on this phone when your HRV dips while you are still",
                    checked = checkIn,
                    onCheckedChange = { checkIn = it; BiofeedbackPrefs.setCheckInEnabled(context, it) },
                )
                GooseSwitchRow(
                    title = "Check-in quiet hours",
                    subtitle = "${hm(window.quietStartMinutes)}–\u2060${hm(window.quietEndMinutes)} · no check-ins",
                    checked = quiet,
                    enabled = checkIn,
                    onCheckedChange = { quiet = it; BiofeedbackPrefs.setQuietHoursEnabled(context, it) },
                )
            }
        }
        item(key = "stress_scoring") {
            GooseSection(title = "Scoring", showBottomRule = false) {
                GooseSwitchRow(
                    title = "Personal baseline",
                    subtitle = if (personalBaseline) "Scored against your multi-day calm heart rate and HRV" else "Scored against today's calmest waking hours",
                    checked = personalBaseline,
                    onCheckedChange = { enabled ->
                        personalBaseline = enabled
                        NoopPrefs.setStressPersonalBaseline(context, enabled)
                    },
                )
                GoosePrimaryButton(text = "Guided breathwork", icon = Icons.Rounded.Air, onClick = onOpenBreathe, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * Demo-only sleep-anchored waking stress curve when SwiftCore has no live strap HR on a demo build.
 * Anchors to the demo night's actual wake boundary (+15m buffer) and masks seeded workout windows.
 */
private fun buildSyntheticDemoStressDay(
    selectedDate: LocalDate,
    zone: ZoneId,
    viewModel: AppViewModel,
    personalBaseline: Boolean,
): CoreStress.Day {
    val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    val nightFrom = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
    val mainNight = CoreRead.nights(nightFrom, dayEnd).maxByOrNull { it.endTs - it.startTs }
    val dayWorkouts = viewModel.workouts.value.filter {
        it.endTs >= dayStart && it.startTs <= dayEnd
    }
    val defaultStart = selectedDate.atTime(DaytimeStress.wakingStartHour, 0).atZone(zone).toEpochSecond()
    val windowStart = if (mainNight != null && mainNight.endTs in dayStart..dayEnd) {
        (mainNight.endTs + 900L).coerceIn(dayStart, dayEnd - 7_200L)
    } else {
        defaultStart
    }
    val windowEnd = selectedDate.atTime(DaytimeStress.wakingEndHour, 0).atZone(zone).toEpochSecond()
        .coerceAtLeast(windowStart + 3_600L)
    val timeline = ArrayList<DaytimeStress.HourPoint>()
    var ts = windowStart
    var idx = 0
    while (ts <= windowEnd - 1_800L) {
        val slotEnd = ts + 1_800L
        val localHour = Instant.ofEpochSecond(ts).atZone(zone).hour
        val inWorkout = dayWorkouts.any { it.startTs < slotEnd && it.endTs > ts }
        val inPostShadow = !inWorkout && dayWorkouts.any { ts in it.endTs..(it.endTs + 1_800L) }
        val pt = when {
            inWorkout -> DaytimeStress.HourPoint(
                hour = localHour,
                startTs = ts,
                level = null,
                meanHr = 126.0,
                rmssd = null,
                maskedForActivity = true,
                maskReason = "workout",
            )
            inPostShadow -> DaytimeStress.HourPoint(
                hour = localHour,
                startTs = ts,
                level = null,
                meanHr = 88.0,
                rmssd = null,
                maskedForActivity = true,
                maskReason = "post_workout_shadow",
            )
            else -> {
                val wave = 1.25 + 0.55 * sin(idx * 0.42) + 0.25 * sin(idx * 0.95)
                val lvl = wave.coerceIn(0.4, 2.35)
                DaytimeStress.HourPoint(
                    hour = localHour,
                    startTs = ts,
                    level = lvl,
                    meanHr = (66.0 + lvl * 7.5),
                    rmssd = (56.0 - lvl * 11.0).coerceAtLeast(18.0),
                    maskedForActivity = false,
                    maskReason = null,
                )
            }
        }
        timeline.add(pt)
        ts += 1_800L
        idx++
    }
    val hours = timeline.filterIndexed { i, _ -> i % 2 == 0 }
    val scored = hours.filter { it.level != null }
    val mean = scored.takeIf { it.isNotEmpty() }?.mapNotNull { it.level }?.average()
    val peak = scored.maxByOrNull { it.level ?: 0.0 }
    val highMin = scored.count { (it.level ?: 0.0) >= DaytimeStress.highBandFloor } * 60
    val maskedHrs = hours.count { it.maskedForActivity }
    return CoreStress.Day(
        result = DaytimeStress.Result(
            hours = hours,
            sustainedHigh = false,
            sustainedRun = 0,
            dayMean = mean,
            peak = peak,
            activityMaskedHours = maskedHrs,
            highStressMinutes = highMin,
            hrOnlyFallback = false,
            timeline = timeline,
        ),
        usesPersonalBaseline = personalBaseline,
        windowStartTs = windowStart,
        windowEndTs = windowEnd,
        windowSource = if (mainNight != null) "sleep_anchored" else "fallback",
        densityMode = "30s_banked",
    )
}

/** `High stress` minutes only on a scored day: an unscored one shows `—`, never a made-up `0m` (A-06). */
internal fun stressHighMinutesText(res: DaytimeStress.Result): String = res.dayMean?.let { "${res.highStressMinutes}m" } ?: "—"

/** The major's context line: why there is no score when the headline is `—`, else the sustained-high run. */
internal fun stressContextLine(res: DaytimeStress.Result): String? = when {
    res.dayMean == null && res.activityMaskedHours > 0 ->
        "No scored hours · ${res.activityMaskedHours}\u00A0h left out for activity · needs awake, still heart rate"
    res.dayMean == null -> "No scored hours · needs awake, still heart rate"
    res.sustainedHigh -> "High for ${res.sustainedRun}h in a row"
    else -> null
}
