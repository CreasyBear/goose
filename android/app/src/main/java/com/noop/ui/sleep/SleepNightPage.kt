package com.noop.ui.sleep

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.analytics.SleepStreamCoverage
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.afterFallingAsleep
import com.noop.biohack.format.dayDidNotLoad
import com.noop.biohack.format.efficient
import com.noop.biohack.format.lastScore
import com.noop.biohack.format.loading
import com.noop.biohack.format.ofNeeded
import com.noop.core.CoreRead
import com.noop.ui.GooseStrapNow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.Apart
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseBeat
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceLayout
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseColorRole
import com.noop.ui.designsystem.components.GooseContributorRow
import com.noop.ui.designsystem.components.GooseDayLine
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.designsystem.components.GooseDayLineSeries
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseGuide
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseNight
import com.noop.ui.designsystem.components.GooseNightColour
import com.noop.ui.designsystem.components.GooseNightGap
import com.noop.ui.designsystem.components.GooseNightHeart
import com.noop.ui.designsystem.components.GooseNightHeartForm
import com.noop.ui.designsystem.components.GooseNightPlot
import com.noop.ui.designsystem.components.GooseNightStage
import com.noop.ui.designsystem.components.GooseNightStageKind
import com.noop.ui.designsystem.components.GoosePlaceholder
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSectionHeader
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.recovery.RecoveryBoard
import com.noop.ui.recovery.RecoveryDay
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.recovery.RecoveryWords
import com.noop.ui.recovery.recoveryOnBoard
import com.noop.ui.recovery.recoverySays
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate
import java.time.ZoneId

/** "Score this night now", while the core offers it for a night that is still settling. */
internal class SleepScoreNow(val working: Boolean, val problem: String?, val run: () -> Unit)

/** Everything the page shows. */
internal class SleepPage(
    val day: LocalDate,
    val today: LocalDate,
    val now: Long,
    val zone: ZoneId,
    val read: RecoveryRead<SleepNightDay>,
    val before: RecoveryRead<SleepNightBefore>,
    val board: RecoveryRead<RecoveryBoard>,
    val strap: GooseStrapNow? = null,
    /** `Tonight, 23:00 to 07:00` */
    val tonight: String? = null,
    val scoreNow: SleepScoreNow? = null,
) {
    val isToday: Boolean get() = !day.isBefore(today)
    val hasFailed: Boolean get() = read is RecoveryRead.NotLoaded
    val figure: GooseShown
        get() = when (val read = read) {
            RecoveryRead.Loading -> GooseShown.Loading
            RecoveryRead.NotLoaded -> GooseShown.Missing(GooseMissing.NotLoaded)
            is RecoveryRead.Done -> SleepWords.asleep(read.value)
        }
}

internal class SleepPageActions(
    val back: () -> Unit = {},
    val select: (LocalDate) -> Unit = {},
    val openCalendar: () -> Unit = {},
    val retry: () -> Unit = {},
    val openMetric: (GooseMetricKey) -> Unit = {},
    val openCompound: (String) -> Unit = {},
    val openPlanner: () -> Unit = {},
    val openHistory: () -> Unit = {},
    /** Without it the row is not there. */
    val openTimeline: (() -> Unit)? = null,
    val openNaps: () -> Unit = {},
    val edit: ((CoreRead.Night) -> Unit)? = null,
    val editUnavailable: String? = null,
)

internal const val SLEEP_PAGE_TAG = "screen.sleepNight"

/**
 * The night that ended on one day: how long it was, the nights before it, what it was made of, its own plot, what was on board, and the
 * night before beside it. The twin of `NightBreakdownScreen.swift`. The page itself, on what it is given.
 */
@Composable
internal fun SleepNightPage(
    page: SleepPage,
    actions: SleepPageActions,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    opensSource: Boolean = false,
) {
    var range by rememberSaveable { mutableIntStateOf(SleepNightDay.RANGES.first()) }
    var compares by rememberSaveable { mutableStateOf(false) }
    var showsSource by rememberSaveable { mutableStateOf(opensSource) }
    val day = page.read.answer
    GooseDetailPage(
        header = header(page, actions),
        modifier = modifier.testTag(SLEEP_PAGE_TAG),
        listState = listState,
        card = card(page, actions),
        figure = { GooseFigure(shown = page.figure, size = GooseFigureSize.Large, supporting = supporting(page)) },
        stateLine = stateLine(page),
        history = { History(page, range, actions.select) { range = it } },
        parts = listOf(stages(page, actions.openMetric)),
        source = listOf(
            night(page),
            recoveryOnBoard(
                // The section of Recovery asks the day for its hours alone.
                day?.let { RecoveryDay(date = it.date, night = it.night) }, page.board, page.isToday, page.now, page.zone, page.hasFailed,
                actions.openCompound,
            ),
        ),
        switches = listOf(compare(page, compares) { compares = it }),
        related = listOf(related(page, actions) { showsSource = true }),
    )
    if (showsSource && day != null) SleepSourceSheet(day, page) { showsSource = false }
}

private fun header(page: SleepPage, actions: SleepPageActions) = GooseHeader(
    title = "Sleep", back = GooseAction("Back", run = actions.back),
    trailing = GooseHeaderTrailing.Strap(page.strap?.state ?: GooseStrapState.NonePaired, open = page.strap?.open),
    day = GooseHeaderDay.of(
        page.day, page.today, syncedAt = page.strap?.syncedAt, now = page.now, zone = page.zone, select = actions.select,
        openCalendar = actions.openCalendar,
    ),
)

private fun card(page: SleepPage, actions: SleepPageActions): (@Composable () -> Unit)? {
    if (!page.hasFailed) return null
    return {
        val again = GooseSheetButton(GooseAction("Try again", run = actions.retry), GooseButtonKind.Main)
        val back = GooseSheetButton(GooseAction("Go to today", run = { actions.select(page.today) }), GooseButtonKind.Secondary)
        GooseCard(
            title = GooseFormatter.dayDidNotLoad(page.day, page.today),
            lines = listOf("Goose could not read this night from the phone.") + if (page.isToday) emptyList() else listOf("Other nights still work."),
            buttons = if (page.isToday) listOf(again) else listOf(back, again),
        )
    }
}

/** Beside a time asleep how much that was of what was needed. Beside a missing one the last night's, under its own date. */
private fun supporting(page: SleepPage): GooseSupporting? {
    val day = page.read.answer ?: return null
    if (page.figure is GooseShown.Value) {
        return GooseSupporting.Reading("Sleep performance", SleepWords.performance(day), line = day.needed?.let { GooseFormatter.ofNeeded(it) })
    }
    val (night, score) = SleepWords.lastPerformance(day) ?: return null
    return GooseSupporting.Reading(
        GooseFormatter.lastScore(night, page.today), GooseShown.Value(GooseFormatter.percent(score)),
        line = if (page.isToday) "Not for last night" else "Not for that night",
    )
}

private fun stateLine(page: SleepPage): (@Composable () -> Unit)? {
    val day = page.read.answer ?: return null
    (page.figure as? GooseShown.Missing)?.let { return missingLine(it.reason, page) }
    // Nights whose stored scores are of an older build, the week before the day included.
    val rebuild = day.rebuild?.takeIf { it.waits(day.date.minusDays(6)) }
    val words = when {
        rebuild != null -> GooseMissing.Rebuilding(rebuild.daysDone, rebuild.daysTotal).text
        // The phone has nothing to work this night out from, so the page says whose it is.
        day.beats.isEmpty() -> SleepWords.source(day)
        else -> null
    }
    return if (words == null) null else ({ GooseText(words, GooseType.Body) })
}

private fun missingLine(reason: GooseMissing, page: SleepPage): (@Composable () -> Unit)? {
    fun titled(title: String, words: String): @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            GooseText(title, GooseType.RowTitle)
            GooseText(words, GooseType.Body)
        }
    }
    return when (reason) {
        GooseMissing.Settling -> ({
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                GooseText("Last night is still settling", GooseType.Body)
                page.scoreNow?.let { now ->
                    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GooseButton(GooseAction("Score this night now", run = now.run), GooseButtonKind.Secondary, working = now.working)
                        now.problem?.let { GooseProblemLine(it) }
                    }
                }
            }
        })
        GooseMissing.NoSleep -> titled(if (page.isToday) "No sleep found last night" else "No sleep found that night", "There was no stretch of sleep to score.")
        GooseMissing.NotWorn -> titled(if (page.isToday) "Not worn last night" else "Not worn that night", "The strap was off, so there is nothing to score.")
        GooseMissing.NoNights -> ({ GooseText("Wear the strap while you sleep. The night stands here once it has synced.", GooseType.Body) })
        else -> null
    }
}

/** The nights, the range choice under them and the line that sums them up. */
@Composable
private fun History(page: SleepPage, range: Int, select: (LocalDate) -> Unit, choose: (Int) -> Unit) {
    val day = page.read.answer
    val (nights, guides) = remember(page.read, page.day, range) {
        day?.let { SleepWords.nights(it, range) } ?: ((range - 1 downTo 0).map {
            GooseNight(page.day.minusDays(it.toLong()), if (page.hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading, height = 0.0)
        } to emptyList<GooseGuide>())
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            edgeToEdge {
                GooseNightPlot(
                    nights, GooseNightColour.Domain(GooseTheme.tokens.sleep), chosen = page.day, today = page.today, open = select, guides = guides,
                    spoken = "Time asleep",
                )
            }
            GooseChoice(
                options = SleepNightDay.RANGES.map { GooseChoiceOption(it.toString(), GooseFormatter.counted(it, "night")) },
                selected = range.toString(), select = { id -> id.toIntOrNull()?.let(choose) }, layout = GooseChoiceLayout.Range,
            )
        }
        Column {
            val lines = when {
                page.hasFailed -> listOf(GooseMissing.NotLoaded.text)
                day == null -> listOf(GooseFormatter.loading(page.day, page.today))
                else -> SleepWords.summary(day.spans.getValue(range))
            }
            for (line in lines) GooseText(line, GooseType.Detail)
        }
    }
}

// The stages

@Composable
private fun GooseNightStageKind.colour(): Color = when (this) {
    GooseNightStageKind.Awake -> GooseTheme.tokens.nightAwake
    GooseNightStageKind.Rem -> GooseTheme.tokens.nightRem
    GooseNightStageKind.Light -> GooseTheme.tokens.nightLight
    GooseNightStageKind.Deep -> GooseTheme.tokens.nightDeep
}

/** Nothing for the time awake, which has no history of its own. */
private val GooseNightStageKind.history: GooseMetricKey?
    get() = when (this) {
        GooseNightStageKind.Awake -> null
        GooseNightStageKind.Rem -> GooseMetricKey.RemMinutes
        GooseNightStageKind.Light -> GooseMetricKey.LightMinutes
        GooseNightStageKind.Deep -> GooseMetricKey.DeepMinutes
    }

private fun stages(page: SleepPage, show: (GooseMetricKey) -> Unit): GooseSection {
    val shown = page.read.answer?.let { SleepWords.stages(it, page.before) }?.associateBy { it.kind }.orEmpty()
    return GooseSection(title = "Stages", note = { TrackKey(if (page.isToday) "Last night" else "This night") }) {
        for (kind in SleepWords.LISTED) {
            val stage = shown[kind]
            GooseContributorRow(
                name = kind.text,
                shown = stage?.shown ?: if (page.hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading,
                track = stage?.track ?: SleepWords.track(kind), note = stage?.context.orEmpty(),
                share = stage?.note?.removeSuffix("."), domain = kind.colour(), swatch = kind.colour(),
                open = kind.history?.let { key -> { show(key) } },
            )
        }
    }
}

/** The marks on a wide track, under the last of them. Only a stage with a measured range shows a band. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrackKey(night: String) {
    val tokens = GooseTheme.tokens
    FlowRow(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        KeyEntry(night, 3.dp, tokens.nowBeam)
        KeyEntry("Six nights before", 1.5.dp, tokens.textPrimary.copy(alpha = 0.6f))
    }
}

@Composable
private fun KeyEntry(words: String, width: Dp, colour: Color) =
    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(width, 12.dp).background(colour, CircleShape))
        GooseText(words, GooseType.Detail)
    }

// The night

private fun night(page: SleepPage): GooseSection {
    val title = if (page.isToday) "Last night" else "The night before"
    val day = when (val read = page.read) {
        RecoveryRead.Loading -> return GooseSection(title = title, above = { GoosePlaceholder(width = 104.dp) }) {}
        RecoveryRead.NotLoaded -> return recoverySays(title, GooseMissing.NotLoaded.text)
        is RecoveryRead.Done -> read.value
    }
    val zone = page.zone
    val slept = day.night.night
    if (slept == null) {
        if (day.night.figures?.hasHours == false) return recoverySays(title, GooseFormatter.onlyNightTotals)
        // The hours of the plot of levels under it, so an empty night has the same clock.
        val hours = RecoveryDay(date = day.date, night = day.night).hours(zone)
        return GooseSection(
            title = title, detail = if (day.isOpen) "Heart rate and sleep stages show when the night has settled." else null,
            above = {
                edgeToEdge {
                    GooseNightHeart(
                        beats = emptyList(), stages = emptyList(), form = GooseNightHeartForm.Levels, start = hours.first, end = hours.last,
                        zone = zone, gaps = listOf(GooseNightGap(hours.first, hours.last, SleepWords.missing(day))),
                    )
                }
            },
        ) {}
    }
    val stages = if (day.isOpen) emptyList() else slept.stages.mapNotNull { span ->
        RecoveryWords.stage(span.stage)?.let { GooseNightStage(it, span.start, span.end) }
    }
    val lowest = day.night.figures?.lowestHeartRate?.takeIf { !day.isOpen }
    return GooseSection(
        title = title, detail = if (stages.isEmpty()) "Heart rate, beats per minute" else "Heart rate, beats per minute, then stages",
        fact = GooseFormatter.timeRange(slept.startTs, slept.endTs, zone),
        above = {
            edgeToEdge {
                if (stages.isEmpty() && !day.isOpen) {
                    // A night that came without its stages is a line and nothing under it.
                    GooseDayLine(
                        lines = listOf(GooseDayLineSeries(null, day.beats.map { GooseDayLineReading(it.at, it.bpm) }, GooseColorRole.TextPrimary)),
                        unit = GooseFormatter.heartRate(0.0).parts.first().unit.orEmpty(), start = slept.startTs, end = slept.endTs, zone = zone,
                        guide = { GooseFormatter.heartRate(it).parts.first().number },
                        read = { RecoveryWords.heartRate(day.beats, it) }, emptyReason = GooseMissing.NotEnoughHeartRate,
                    )
                } else {
                    GooseNightHeart(
                        beats = day.beats, stages = stages, form = GooseNightHeartForm.Levels, start = slept.startTs, end = slept.endTs, zone = zone,
                        lowest = lowest?.let { GooseBeat(it.at, it.bpm) },
                    )
                }
            }
        },
    ) {
        GooseListRow(
            title = "In bed", detail = slept.efficiency?.takeIf { !day.isOpen }?.let { GooseFormatter.efficient(it * 100) },
            kind = GooseRowKind.Reading(
                if (day.isOpen) GooseShown.Missing(GooseMissing.Settling)
                else GooseShown.Value(GooseFormatter.duration((slept.endTs - slept.startTs) / 60.0)),
            ),
        )
        GooseListRow(
            title = "Lowest heart rate",
            detail = lowest?.let { low -> fellAsleep(slept)?.let { GooseFormatter.afterFallingAsleep(low.at, it) } },
            kind = GooseRowKind.Reading(
                lowest?.let { GooseShown.Value(GooseFormatter.heartRate(it.bpm)) }
                    ?: GooseShown.Missing(if (day.isOpen) GooseMissing.Settling else GooseMissing.NotEnoughHeartRate),
            ),
        )
        if (!day.isOpen && slept.unstagedMinutes >= 1) {
            GooseListRow(
                title = "Without a stage", detail = "The strap read too little to tell",
                kind = GooseRowKind.Reading(GooseShown.Value(GooseFormatter.duration(slept.unstagedMinutes))),
            )
        }
    }
}

/** The start of the first stage that is sleep. */
private fun fellAsleep(night: CoreRead.Night): Long? = night.stages.firstOrNull { it.stage in setOf("light", "deep", "rem", "asleep") }?.start

// The night before

private fun compare(page: SleepPage, compares: Boolean, change: (Boolean) -> Unit): GooseSection {
    val title = GooseFormatter.shortDate(page.day.minusDays(1), page.today)
    val day = page.read.answer
    return GooseSection(title = "Compare") {
        when {
            page.hasFailed -> GooseListRow(title = title, kind = GooseRowKind.NotYet(GooseMissing.NotLoaded.text))
            day == null -> GooseListRow(title = title, kind = GooseRowKind.Reading(GooseShown.Loading))
            else -> {
                val why = SleepWords.whyNotCompared(day)
                if (why != null) {
                    GooseListRow(title = title, kind = GooseRowKind.NotYet(why))
                } else {
                    GooseListRow(title = title, detail = "Sets that night beside this one", kind = GooseRowKind.Toggle(compares, change))
                    if (compares) {
                        for (row in SleepWords.compared(day)) GooseListRow(title = row.name, detail = row.line, kind = GooseRowKind.Reading(row.before))
                    }
                }
            }
        }
    }
}

// Related

private fun related(page: SleepPage, actions: SleepPageActions, openSource: () -> Unit): GooseSection {
    val day = page.read.answer
    val failed = GooseMissing.NotLoaded.text.takeIf { page.hasFailed }
    return GooseSection(title = "Related") {
        GooseListRow(title = "Sleep planner", detail = page.tonight, kind = GooseRowKind.Link(), open = actions.openPlanner)
        GooseListRow(
            title = "Sleep history", detail = failed ?: day?.let { GooseFormatter.counted(it.nightsRecorded, "night") }, kind = GooseRowKind.Link(),
            open = actions.openHistory,
        )
        actions.openTimeline?.let { GooseListRow(title = "Timeline", detail = "Your doses, meals and workouts", kind = GooseRowKind.Link(), open = it) }
        if (failed != null) {
            for (title in listOf("Edit this night", "Naps", "Where this came from")) GooseListRow(title = title, kind = GooseRowKind.NotYet(failed))
        } else if (day != null) {
            val night = day.night.night
            val edit = actions.edit
            when {
                night == null -> GooseListRow("Edit this night", GooseRowKind.NotYet(SleepWords.missing(day).text))
                day.isOpen -> GooseListRow("Edit this night", GooseRowKind.NotYet(GooseMissing.Settling.text))
                night.displayedRef?.logicalDay != day.date.toString() || edit == null || actions.editUnavailable != null ->
                    GooseListRow("Edit this night", GooseRowKind.NotYet(actions.editUnavailable ?: "This night is read-only."))
                else -> GooseListRow("Edit this night", GooseRowKind.Link(), detail = "Times and stages", open = { edit(night) })
            }
            val naps = when (val before = page.before) {
                RecoveryRead.Loading -> null
                RecoveryRead.NotLoaded -> GooseMissing.NotLoaded.text
                is RecoveryRead.Done -> before.value.naps.size.takeIf { it > 0 }?.let { GooseFormatter.counted(it, "nap") } ?: "None"
            }
            GooseListRow(title = "Naps", detail = naps, kind = GooseRowKind.Link(), open = actions.openNaps)
            SleepWords.source(day)?.let { GooseListRow(title = "Where this came from", detail = it, kind = GooseRowKind.Link(), open = openSource) }
        }
    }
}

// Where it came from

/** A sheet that only reads: whose night it is, and how much of it the strap read. */
@Composable
private fun SleepSourceSheet(day: SleepNightDay, page: SleepPage, dismiss: () -> Unit) {
    val recorded = page.before.answer?.recorded
    val coverage = recorded?.coverage?.takeIf { it.expectedSeconds > 0 }
    GooseSheet(title = "Where this came from", dismiss = dismiss, footer = {}) {
        Apart(GooseSpacing.S40) {
            GooseRows(inSheet = true) {
                SleepWords.source(day)?.let {
                    GooseListRow(title = GooseFormatter.shortDate(day.date, page.today), detail = it, kind = GooseRowKind.Fact(), inSheet = true)
                }
                val start = recorded?.detectorStartTs
                val end = recorded?.detectorEndTs
                if (start != null && end != null) {
                    GooseListRow(title = "Found by the strap", kind = GooseRowKind.Fact(GooseFormatter.timeRange(start, end, page.zone)), inSheet = true)
                }
            }
            if (coverage != null) {
                Column {
                    GooseSectionHeader("What the strap read")
                    GooseRows(inSheet = true) {
                        for ((name, seconds) in streams(coverage)) {
                            GooseListRow(
                                title = name, inSheet = true,
                                kind = GooseRowKind.Reading(GooseShown.Value(GooseFormatter.percent(seconds.toDouble() / coverage.expectedSeconds * 100))),
                            )
                        }
                    }
                }
                GooseText("Each is the share of the night in which the strap had such a reading.", GooseType.Body)
            } else {
                GooseText(
                    if (page.before is RecoveryRead.NotLoaded) GooseMissing.NotLoaded.text
                    else "The strap did not record this night, so there are no readings to list.",
                    GooseType.Body,
                )
            }
        }
    }
}

private fun streams(coverage: SleepStreamCoverage): List<Pair<String, Int>> = listOf(
    "Heart rate" to coverage.hrSeconds, "Every beat" to coverage.rrSeconds, "Movement" to coverage.gravitySeconds,
    "Skin temperature" to coverage.skinTempSeconds,
)
