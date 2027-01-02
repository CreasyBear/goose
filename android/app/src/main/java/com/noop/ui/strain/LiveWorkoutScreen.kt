package com.noop.ui.strain

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.distance
import com.noop.biohack.format.fromYourWeight
import com.noop.biohack.format.nowAt
import com.noop.biohack.format.pace
import com.noop.biohack.format.since
import com.noop.biohack.format.strainOf21
import com.noop.biohack.format.useTimeButton
import com.noop.biohack.format.zone
import com.noop.biohack.format.zoneNow
import com.noop.sample.inSample
import com.noop.core.CoreHeartZones
import com.noop.core.CoreRead
import com.noop.core.CoreRecord
import com.noop.core.runCatchingCancellable
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.GooseSessionClocks
import com.noop.domain.GooseLogic
import com.noop.location.GpsSession
import com.noop.prefs.UnitSystem
import com.noop.ui.ActiveWorkoutClock
import com.noop.ui.AppViewModel
import com.noop.ui.GooseStrapNow
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.WorkoutVoicePrefs
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseButtonPair
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseColorRole
import com.noop.ui.designsystem.components.GooseDayLine
import com.noop.ui.designsystem.components.GooseDayLineHeight
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.designsystem.components.GooseDayLineSeries
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GoosePlaceholder
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.designsystem.components.GooseTimePicker
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.edgeToEdge
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal fun shouldStreamLiveWorkoutRealtimeHr(active: AppViewModel.ActiveWorkout?): Boolean =
    active != null && active.pausedAtMs == null

internal suspend fun observeLiveWorkoutRealtimeHr(
    lifecycle: Lifecycle,
    shouldStream: Boolean,
    onRequest: () -> Unit,
    onRelease: () -> Unit,
) {
    if (!shouldStream) return
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        onRequest()
        try {
            awaitCancellation()
        } finally {
            onRelease()
        }
    }
}

/** What the core says of the session that runs, from the record it keeps. */
internal class LiveSession(
    /** Seconds in zones 1 to 5. Empty when the session counts none. */
    val zoneSeconds: List<Double> = emptyList(),
    val energy: CoreRead.WorkoutEnergy? = null,
    val hasCoreFigures: Boolean = false,
    val strain: Double? = null,
    val peak: Int? = null,
) {
    companion object {
        /** Null when the core could not say. */
        suspend fun read(context: Context): LiveSession? {
            val running = runCatchingCancellable { CoreRecord.ask("workout.readRunning") }.getOrNull() ?: return null
            val hasCoreFigures = running.has("strain") || running.has("maxHr")
            val strain = running.optDouble("strain").takeIf { running.has("strain") && it.isFinite() }?.let(GooseLogic::effortToWhoopStrain)
            val peak = running.optInt("maxHr").takeIf { running.has("maxHr") && it > 0 }
            return LiveSession(zoneSeconds(running), TrendsAndPhysiologyStore.readRunningWorkoutEnergy(context), hasCoreFigures, strain, peak)
        }

        private fun zoneSeconds(running: JSONObject): List<Double> =
            running.optJSONArray("zoneSeconds")?.let { all -> List(all.length()) { all.getDouble(it) } }.orEmpty()
    }
}

/**
 * The session that runs now: the heart rate, the time, the zones and what it came to so far. The twin of `LiveWorkoutScreen.swift`.
 *
 * It works nothing out and holds no clock. The session is the view model's, which goes on without this page. The heart rate is the
 * core's of this second, so an old one never stands as live.
 */
@Composable
fun LiveWorkoutScreen(viewModel: AppViewModel, onClose: () -> Unit, onStart: (() -> Unit)? = null) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val active by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val heart by viewModel.liveHeart.collectAsStateWithLifecycle()
    val notice by viewModel.endNotice.collectAsStateWithLifecycle()
    val endQuestion by viewModel.endQuestion.collectAsStateWithLifecycle()
    val unreadable by viewModel.unreadableWorkout.collectAsStateWithLifecycle()
    val gps by GpsSession.state.collectAsStateWithLifecycle()
    val unit = rememberDistanceUnitSystem()
    val start = active?.startMs

    val streams = !inSample() && shouldStreamLiveWorkoutRealtimeHr(active)
    LaunchedEffect(viewModel, lifecycleOwner, streams) {
        observeLiveWorkoutRealtimeHr(lifecycleOwner.lifecycle, streams, viewModel::requestRealtimeHr, viewModel::releaseRealtimeHr)
    }

    var isWorking by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(GooseSessionClocks.current().nowMs()) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = GooseSessionClocks.current().nowMs()
                isWorking = viewModel.savingWorkout
                delay(1_000L)
            }
        }
    }

    var live by remember(start) { mutableStateOf<LiveSession?>(null) }
    var zones by remember(start) { mutableStateOf<CoreHeartZones.Zones?>(null) }
    LaunchedEffect(start, lifecycleOwner) {
        if (start == null) return@LaunchedEffect
        zones = TrendsAndPhysiologyStore.readWorkoutZones(context, start / 1000L)
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                LiveSession.read(context)?.let { live = it }
                delay(ASK_EVERY_MS)
            }
        }
    }

    // It leaves once the session is stored or gone, not at the tap: a refused save keeps it here.
    var hadOne by remember { mutableStateOf(false) }
    LaunchedEffect(active == null) { if (active != null) hadOne = true else if (hadOne) onClose() }

    var question by rememberSaveable { mutableStateOf<LiveQuestion?>(null) }
    // The user said yes to less than a minute. The core asks once more, and this is the answer.
    var savesShort by remember { mutableStateOf(false) }
    LaunchedEffect(active?.askedShort) {
        if (savesShort && active?.askedShort == true) {
            savesShort = false
            viewModel.endWorkout()
        }
    }
    var speaks by remember { mutableStateOf(WorkoutVoicePrefs.enabled(context)) }
    val seconds = active?.let {
        ActiveWorkoutClock.activeElapsedSeconds(startMs = it.startMs, pausedAtMs = it.pausedAtMs, pausedDurationMs = it.pausedDurationMs, nowMs = it.endedAtMs ?: nowMs)
    } ?: 0L
    val zone = GooseSessionClocks.current().zone

    fun save() {
        viewModel.endWorkout()
        isWorking = viewModel.savingWorkout
    }

    LiveContent(
        page = LivePage(
            session = active, now = nowMs / 1000L, seconds = seconds, zone = zone, bpm = heart.bpm, zones = zones, live = live,
            strap = LocalGooseStrapNow.current, isWorking = isWorking, problem = notice?.takeIf { it.isNotBlank() && !(savesShort && active?.askedShort == true) },
            unreadable = unreadable, miles = unit == UnitSystem.IMPERIAL, noRoute = gps.noRoute?.line, speaks = speaks,
        ),
        actions = LiveActions(
            back = onClose, start = onStart, pause = viewModel::toggleWorkoutPause,
            finish = {
                val session = active
                if (session != null && session.endedAtMs == null && seconds < SHORT_SECONDS) question = LiveQuestion.Short else save()
            },
            discard = { question = LiveQuestion.Discard },
            speak = {
                speaks = it
                WorkoutVoicePrefs.setBool(context, WorkoutVoicePrefs.ENABLED, it)
            },
        ),
    )

    val asked = endQuestion
    when {
        asked != null && start != null -> EndSheet(
            words = asked.title.removeSuffix(" When did it end?"), start = start / 1000L, now = nowMs / 1000L, zone = zone, today = strainDayOf(nowMs / 1000L, zone),
            dismiss = viewModel::dismissEndQuestion,
            end = { minutes ->
                viewModel.endWorkoutAt(minutes)
                isWorking = viewModel.savingWorkout
            },
        )
        question == LiveQuestion.Discard -> AskSheet(
            title = "Discard this session?", words = "Its time and its heart rate go. This cannot be undone.",
            answer = GooseSheetButton(
                GooseAction("Discard session") {
                    question = null
                    viewModel.discardWorkout()
                },
                GooseButtonKind.Destructive,
            ),
            goesOn = { question = null },
        )
        question == LiveQuestion.Short -> AskSheet(
            title = "Save less than a minute?", words = "The session has only just begun.",
            answer = GooseSheetButton(
                GooseAction("Save session") {
                    question = null
                    savesShort = true
                    save()
                },
                GooseButtonKind.Secondary,
            ),
            goesOn = { question = null },
        )
    }
}

internal enum class LiveQuestion { Discard, Short }

/** How often the core is asked again. The heart rate and the time move each second. */
private const val ASK_EVERY_MS = 5_000L

/** Under a minute the core asks before it saves. The page asks first, while the session can still go on. */
private const val SHORT_SECONDS = 60L

/** Two readings further apart than this are not joined. */
private const val LONGEST_SILENCE = 30L

internal const val LIVE_PAGE_TAG = "screen.strain.liveWorkout"

/** Everything the page shows. */
internal class LivePage(
    /** Null when none runs. */
    val session: AppViewModel.ActiveWorkout?,
    val now: Long,
    /** Of the session, without its pauses. */
    val seconds: Long,
    val zone: ZoneId,
    /** The live heart rate. Null when there is none now. */
    val bpm: Int? = null,
    val zones: CoreHeartZones.Zones? = null,
    val live: LiveSession? = null,
    val strap: GooseStrapNow? = null,
    val isWorking: Boolean = false,
    /** What went wrong with the last tap, or with the session. */
    val problem: String? = null,
    val unreadable: Boolean = false,
    val miles: Boolean = false,
    val noRoute: String? = null,
    val speaks: Boolean = false,
) {
    /** Whole minutes that have passed, so that the time never runs ahead of the clock. */
    val minutes: Double get() = (seconds / 60).toDouble()

    /** Every reading at the moment it came. One without a value stands where a pause began, so the line breaks there. */
    val beats: List<GooseDayLineReading> by lazy {
        val readings = session?.samples.orEmpty().map { GooseDayLineReading(it.ts, it.bpm.toDouble()) }
        val breaks = session?.pauses.orEmpty().map { GooseDayLineReading((it.startMs + 999) / 1000L, null) }
        if (breaks.isEmpty()) readings else (readings + breaks).sortedBy { it.at }
    }
}

/** A way out that is null has no button. */
internal class LiveActions(
    val back: () -> Unit = {},
    val start: (() -> Unit)? = null,
    val pause: () -> Unit = {},
    val finish: () -> Unit = {},
    val discard: () -> Unit = {},
    val speak: (Boolean) -> Unit = {},
)

/** The page itself, on what it is given. */
@Composable
internal fun LiveContent(page: LivePage, actions: LiveActions) {
    val session = page.session ?: return NothingRuns(page, actions)
    val isEnded = session.endedAtMs != null
    val isPaused = session.pausedAtMs != null && !isEnded
    val state = when {
        isEnded -> "Finished, and not saved yet."
        session.autoPaused -> "Paused while you stand still. It goes on when you move."
        isPaused -> "Paused. The time and the heart rate do not count."
        page.bpm == null -> "No heart rate is being recorded. The time goes on."
        else -> null
    }
    val problem: @Composable () -> Unit = { page.problem?.let { GooseProblemLine(text = it) } }
    val stateLine: @Composable () -> Unit = { state?.let { GooseText(it, GooseType.Body) } }
    GooseDetailPage(
        header = header(session.sport.name, page, actions),
        modifier = Modifier.testTag(LIVE_PAGE_TAG),
        card = problem.takeIf { page.problem != null },
        figure = { Figure(page, session) },
        stateLine = stateLine.takeIf { state != null },
        history = { Line(page, session, isPaused, isEnded, actions) },
        parts = listOf(zoneTimes(page), soFar(page, session), whileItRuns(page, session, actions)),
        last = {
            GooseButton(
                label = "Discard session", kind = GooseButtonKind.Destructive, enabled = !page.isWorking, modifier = Modifier.fillMaxWidth(),
                press = actions.discard,
            )
        },
    )
}

private fun header(title: String, page: LivePage, actions: LiveActions) = GooseHeader(
    title = title, back = GooseAction("Back", run = actions.back),
    trailing = GooseHeaderTrailing.Strap(page.strap?.state ?: GooseStrapState.NonePaired, open = page.strap?.open),
)

/** A page that was opened from somewhere old, or a session that cannot be read. */
@Composable
private fun NothingRuns(page: LivePage, actions: LiveActions) {
    val problem: @Composable () -> Unit = { page.problem?.let { GooseProblemLine(text = it) } }
    val header = header("Live session", page, actions)
    if (page.unreadable) {
        GooseDetailPage(
            header = header, modifier = Modifier.testTag(LIVE_PAGE_TAG), figure = {},
            card = {
                GooseCard(
                    title = "The running session cannot be read", lines = listOf(page.problem ?: "No other one can start before it is discarded."),
                    buttons = listOf(GooseSheetButton(GooseAction("Discard session", run = actions.discard), GooseButtonKind.Destructive)),
                )
            },
        )
    } else {
        GooseDetailPage(
            header = header, modifier = Modifier.testTag(LIVE_PAGE_TAG),
            figure = {
                GooseEmptyState(
                    title = "No session is running", sentence = "Start one and its heart rate shows here.",
                    button = actions.start?.let { GooseAction("Start a session", run = it) },
                )
            },
            stateLine = problem.takeIf { page.problem != null },
        )
    }
}

@Composable
private fun Figure(page: LivePage, session: AppViewModel.ActiveWorkout) {
    val status = page.bpm?.let { bpm ->
        page.zones?.let { zones ->
            val number = zones.zoneNumber(bpm.toDouble()) ?: 0
            val limits = zones.zones.firstOrNull { it.number == maxOf(1, number) }
            val words = GooseFormatter.zoneNow(
                number, first = limits?.firstBpm.takeIf { number > 0 },
                last = if (number == 0) limits?.firstBpm else limits?.lastBpm.takeIf { number < 5 },
            )
            words to GooseTone.None
        }
    }
    val none = if (page.strap == null || page.strap.state == GooseStrapState.NonePaired) GooseMissing.NoStrap else GooseMissing.NotMeasured
    GooseFigure(
        shown = page.bpm?.let { GooseShown.Value(GooseFormatter.heartRate(it.toDouble())) } ?: GooseShown.Missing(none),
        size = GooseFigureSize.Large, label = GooseFormatter.nowAt(page.now, page.zone), status = status,
        supporting = GooseSupporting.Reading(
            "Time", GooseShown.Value(GooseFormatter.duration(page.minutes)), line = GooseFormatter.since(session.startMs / 1000L, page.zone),
        ),
    )
}

@Composable
private fun Line(page: LivePage, session: AppViewModel.ActiveWorkout, isPaused: Boolean, isEnded: Boolean, actions: LiveActions) {
    val beats = page.beats
    val start = session.startMs / 1000L
    // The line meets the beam at the latest reading, as long as that one is live.
    val latest = beats.lastOrNull { it.value != null }?.at
    val present = latest?.takeIf { page.now - it <= 2 * ASK_EVERY_MS / 1000 } ?: page.now
    // The plot has a sixth of its width ahead of now, and at least a minute of session.
    val gone = maxOf(60L, page.now - start)
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
        edgeToEdge {
            GooseDayLine(
                lines = listOf(GooseDayLineSeries(name = null, readings = beats, colour = GooseColorRole.Strain)),
                unit = GooseFormatter.heartRate(0.0).parts.first().unit.orEmpty(), start = start, end = start + gone + gone / 5, zone = page.zone,
                guide = { GooseFormatter.heartRate(it).parts.first().number }, read = { nearest(it, beats, page.zones, LONGEST_SILENCE) },
                emptyReason = GooseMissing.NotEnoughHeartRate, longestSilence = LONGEST_SILENCE, now = maxOf(present, start),
                height = GooseDayLineHeight.Large,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12), horizontalAlignment = Alignment.CenterHorizontally) {
            GooseButtonPair(
                listOf(
                    GooseSheetButton(
                        GooseAction(if (isPaused) "Resume" else "Pause", enabled = !page.isWorking && !isEnded, run = actions.pause), GooseButtonKind.Secondary,
                    ),
                    GooseSheetButton(GooseAction(if (isEnded) "Save session" else "Finish", run = actions.finish), GooseButtonKind.Main),
                ),
                working = page.isWorking,
            )
            GooseText("Goes on when you leave this page", GooseType.Detail)
        }
    }
}

private fun zoneTimes(page: LivePage): GooseSection {
    val title = "Time in zones"
    fun said(words: String) = GooseSection(title, above = { GooseText(words, GooseType.Body) }) {}
    val live = page.live ?: return GooseSection(title, above = { GoosePlaceholder(width = 104.dp) }) {}
    val zones = page.zones
    if (live.zoneSeconds.size != 5 || zones == null) return said("Set your age in Profile to see the zones.")
    if (page.session?.samples.isNullOrEmpty()) return said(GooseMissing.NotEnoughHeartRate.text)
    val rows = GooseZoneRow.running(live.zoneSeconds, page.minutes, zones)
    return GooseSection(title) { for (row in rows) GooseZoneTime(row) }
}

private fun soFar(page: LivePage, session: AppViewModel.ActiveWorkout): GooseSection {
    val live = page.live
    val energy = live?.energy
    val peak = if (live?.hasCoreFigures == true) live.peak else session.peakHr.takeIf { it > 0 }
    val strain = if (live?.hasCoreFigures == true) live.strain else GooseLogic.effortToWhoopStrain(session.liveStrain)
    fun shown(readout: GooseReadout?, reason: GooseMissing) = readout?.let { GooseShown.Value(it) } ?: GooseShown.Missing(reason)
    return GooseSection("So far") {
        GooseListRow(
            title = "Energy", detail = GooseFormatter.fromYourWeight(page.minutes).takeIf { energy?.withoutHeartRate == true },
            kind = GooseRowKind.Reading(if (page.live == null) GooseShown.Loading else shown(energy?.readout, GooseMissing.NotMeasured)),
        )
        GooseListRow(
            title = "Peak heart rate", detail = session.samples.firstOrNull { it.bpm == peak }?.let { GooseFormatter.time(it.ts, page.zone) },
            kind = GooseRowKind.Reading(shown(peak?.let { GooseFormatter.heartRate(it.toDouble()) }, GooseMissing.NotEnoughHeartRate)),
        )
        GooseListRow(
            title = "Strain", kind = GooseRowKind.Reading(shown(strain?.let { GooseFormatter.strainOf21(it) }, GooseMissing.NotEnoughHeartRate)),
        )
        if (session.gpsEnabled) {
            GooseListRow(
                title = "Distance", detail = page.noRoute ?: session.paceSecPerKm?.let { GooseFormatter.pace(it, page.miles) },
                kind = GooseRowKind.Reading(
                    shown(session.distanceM.takeIf { it > 0 }?.let { GooseFormatter.distance(it, page.miles) }, GooseMissing.NotMeasured),
                ),
            )
        }
    }
}

/** Only on this phone: the iPhone has no voice and no zone to keep to. */
private fun whileItRuns(page: LivePage, session: AppViewModel.ActiveWorkout, actions: LiveActions) = GooseSection("While it runs") {
    session.targetZone?.let { GooseListRow(title = "Zone to keep to", kind = GooseRowKind.Fact(GooseFormatter.zone(it))) }
    GooseListRow(
        title = "Spoken cues", detail = "The time, the distance and the heart rate", kind = GooseRowKind.Toggle(page.speaks, actions.speak),
    )
}

/** A question with one answer that acts. The safe one is the main button. */
@Composable
private fun AskSheet(title: String, words: String, answer: GooseSheetButton, goesOn: () -> Unit) {
    GooseSheet(
        title = title, dismiss = goesOn,
        footer = { GooseSheetFooter(lines = emptyList(), buttons = listOf(answer, GooseSheetButton(GooseAction("Keep going", run = goesOn), GooseButtonKind.Main))) },
    ) { GooseText(words, GooseType.Body) }
}

/** It ran longer than a session can be. Only the user knows when it stopped. [end] takes minutes after midnight. */
@Composable
private fun EndSheet(words: String, start: Long, now: Long, zone: ZoneId, today: LocalDate, dismiss: () -> Unit, end: (Int) -> Unit) {
    var choice by remember { mutableStateOf<GooseTimeChoice>(GooseTimeChoice.Empty) }
    val at = (choice as? GooseTimeChoice.At)?.moment
    // The end is handed on as a time of day, so it has to lie in the day after the start.
    val fits = at != null && at > start && at - start < 86_400
    GooseSheet(
        title = "When did it end?", dismiss = dismiss,
        footer = {
            val label = at?.let { GooseFormatter.useTimeButton(it, zone, today) } ?: (choice as? GooseTimeChoice.Unset)?.asks ?: "Choose a time"
            GooseSheetFooter(
                lines = emptyList(),
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction(label, enabled = fits) {
                            if (at != null) end(Instant.ofEpochSecond(at).atZone(zone).let { it.hour * 60 + it.minute })
                        },
                        GooseButtonKind.Main,
                    ),
                ),
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            GooseText(words, GooseType.Body)
            GooseTimePicker(
                choice = choice, day = strainDayOf(start, zone), today = today, zone = zone, now = now, listedUnder = { strainDayOf(it, zone) },
                change = { choice = it }, offersNow = false,
                problem = "It has to end after its start, and within a day of it".takeIf { at != null && !fits },
            )
        }
    }
}
