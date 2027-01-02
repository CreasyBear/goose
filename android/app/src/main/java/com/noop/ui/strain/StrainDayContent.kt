package com.noop.ui.strain

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.GooseValueSource
import com.noop.biohack.format.dayDidNotLoad
import com.noop.biohack.format.distance
import com.noop.biohack.format.dosesTaken
import com.noop.biohack.format.fromTo
import com.noop.biohack.format.highestHeartRate
import com.noop.biohack.format.inSessions
import com.noop.biohack.format.loading
import com.noop.biohack.format.session
import com.noop.biohack.format.sessionThatDay
import com.noop.biohack.format.steps
import com.noop.biohack.format.zone
import com.noop.data.WorkoutRow
import com.noop.ui.GooseStrapNow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseAmountBar
import com.noop.ui.designsystem.components.GooseBeam
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseChartAxis
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceLayout
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseColorRole
import com.noop.ui.designsystem.components.GooseDayLine
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.designsystem.components.GooseDayLineSeries
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseEvent
import com.noop.ui.designsystem.components.GooseEventLine
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseNight
import com.noop.ui.designsystem.components.GooseNightColour
import com.noop.ui.designsystem.components.GooseNightPlot
import com.noop.ui.designsystem.components.GoosePlaceholder
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseStack
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTrackWidth
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.recovery.RecoveryRead
import java.time.LocalDate
import java.time.ZoneId

/** Everything the page shows. */
internal class StrainPage(
    val day: LocalDate,
    val today: LocalDate,
    val now: Long,
    val zone: ZoneId,
    val read: RecoveryRead<StrainDay>,
    val strap: GooseStrapNow? = null,
    val isPaired: Boolean = true,
    /** The sport of the session that runs now. */
    val running: String? = null,
    val miles: Boolean = false,
) {
    val isToday: Boolean get() = !day.isBefore(today)
    val hasFailed: Boolean get() = read is RecoveryRead.NotLoaded

    /** What stands in place of a value while the day is read, or when it could not be. */
    val waiting: GooseShown get() = if (hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading
    val figure: GooseShown get() = read.answer?.let { StrainWords.strain(it, isPaired) } ?: waiting
}

/** A way out that is null has no chevron. */
internal class StrainActions(
    val back: () -> Unit = {},
    val select: (LocalDate) -> Unit = {},
    val openCalendar: () -> Unit = {},
    val retry: () -> Unit = {},
    val addSession: () -> Unit = {},
    val openSession: (WorkoutRow) -> Unit = {},
    val openLive: (() -> Unit)? = null,
    val openDoses: (() -> Unit)? = null,
    val openAll: ((newest: WorkoutRow) -> Unit)? = null,
    val openTimeline: () -> Unit = {},
    val openLiveHeartRate: (() -> Unit)? = null,
    val openProfile: (() -> Unit)? = null,
)

internal const val STRAIN_PAGE_TAG = "screen.strainAndWorkouts"

/** The page itself, on what it is given. [likelySession] draws nothing when there is none to confirm. */
@Composable
internal fun StrainContent(page: StrainPage, actions: StrainActions, likelySession: @Composable () -> Unit = {}) {
    var range by rememberSaveable { mutableIntStateOf(StrainDay.RANGES.first()) }
    var showsSource by rememberSaveable { mutableStateOf(false) }
    val day = page.read.answer
    val source = day?.let(StrainWords::source)
    GooseDetailPage(
        header = GooseHeader(
            title = "Strain", back = GooseAction("Back", run = actions.back),
            trailing = GooseHeaderTrailing.Strap(page.strap?.state ?: GooseStrapState.NonePaired, open = page.strap?.open),
            day = GooseHeaderDay.of(
                page.day, page.today, syncedAt = page.strap?.syncedAt, now = page.now, zone = page.zone, select = actions.select,
                openCalendar = actions.openCalendar,
            ),
        ),
        modifier = Modifier.testTag(STRAIN_PAGE_TAG),
        card = { if (page.hasFailed) NotLoadedCard(page, actions) else likelySession() },
        figure = { GooseFigure(shown = page.figure, size = GooseFigureSize.Medium, supporting = supporting(page)) },
        stateLine = stateLine(page),
        history = { History(page, range, actions.select) { range = it } },
        parts = listOf(zones(page), activity(page, actions)),
        source = listOf(theDay(page, actions)),
        earlier = listOf(earlier(page, actions)),
        related = listOf(related(page, actions) { showsSource = true }),
    )
    if (showsSource && day != null && source != null) {
        StrainSourceSheet(day, source, page) { showsSource = false }
    }
}

@Composable
private fun NotLoadedCard(page: StrainPage, actions: StrainActions) {
    val again = GooseSheetButton(GooseAction("Try again", run = actions.retry), GooseButtonKind.Main)
    val back = GooseSheetButton(GooseAction("Go to today", run = { actions.select(page.today) }), GooseButtonKind.Secondary)
    GooseCard(
        title = GooseFormatter.dayDidNotLoad(page.day, page.today),
        lines = listOf("Goose could not read this day from the phone.") + if (page.isToday) emptyList() else listOf("Other days still work."),
        buttons = if (page.isToday) listOf(again) else listOf(back, again),
    )
}

private fun supporting(page: StrainPage): GooseSupporting? {
    val day = page.read.answer ?: return null
    val strain = day.strain ?: return null
    return GooseSupporting.Reading(
        if (page.isToday) "Today so far" else "The whole day", StrainWords.against7Days(strain, day), line = "vs 7 days",
    )
}

/** Why there is none when the reason beside the dash does not say it, or what the strain rests on when that is unusual. */
private fun stateLine(page: StrainPage): (@Composable () -> Unit)? {
    val day = page.read.answer ?: return null
    val rebuild = day.rebuild?.takeIf { it.waits(day.date.minusDays(6)) }
    val words = rebuild?.let { GooseMissing.Rebuilding(it.daysDone, it.daysTotal).text } ?: StrainWords.restsOn(day)
    return if (words == null) null else ({ GooseText(words, GooseType.Body) })
}

/** The days, the range choice under them and the line that sums them up. */
@Composable
private fun History(page: StrainPage, range: Int, select: (LocalDate) -> Unit, choose: (Int) -> Unit) {
    val day = page.read.answer
    val days = remember(page.read, page.day, page.isPaired, range) {
        day?.let { StrainWords.days(it, range, page.isPaired) }
            ?: (range - 1 downTo 0).map { GooseNight(page.day.minusDays(it.toLong()), page.waiting, height = 0.0) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            edgeToEdge {
                GooseNightPlot(
                    days, GooseNightColour.Domain(GooseTheme.tokens.strain), chosen = page.day, today = page.today, open = select, spoken = "Strain",
                )
            }
            GooseChoice(
                options = StrainDay.RANGES.map { GooseChoiceOption(it.toString(), GooseFormatter.counted(it, "day")) },
                selected = range.toString(), select = { id -> id.toIntOrNull()?.let(choose) }, layout = GooseChoiceLayout.Range,
            )
        }
        Column {
            val lines = when {
                page.hasFailed -> listOf(GooseMissing.NotLoaded.text)
                day == null -> listOf(GooseFormatter.loading(page.day, page.today))
                else -> day.summaries.getValue(range)
            }
            for (line in lines) GooseText(line, GooseType.Detail)
        }
    }
}

// ---- What it is made of ----

/** A section with nothing to draw keeps its title and says why. */
private fun said(title: String, words: String) = GooseSection(title, above = { GooseText(words, GooseType.Body) }) {}

private fun waiting(title: String, page: StrainPage) =
    if (page.hasFailed) said(title, GooseMissing.NotLoaded.text) else GooseSection(title, above = { GoosePlaceholder(width = 104.dp) }) {}

private fun zones(page: StrainPage): GooseSection {
    val title = "Time in zones while active"
    val day = page.read.answer ?: return waiting(title, page)
    if (day.sessions.isEmpty()) return said(title, "There is no session on this day.")
    val rows = GooseZoneRow.all(day.zoneSeconds, day.zones)
    if (rows.isEmpty()) return said(title, GooseMissing.NotEnoughHeartRate.text)
    val note: @Composable () -> Unit = { GooseText("A session without enough heart rate is not in these", GooseType.Detail) }
    return GooseSection(title, note = note.takeIf { day.isZonesPartial }) { for (row in rows) GooseZoneTime(row) }
}

/** One zone: its beats, its minutes of the whole, and the same as a bar. */
@Composable
internal fun GooseZoneTime(row: GooseZoneRow) {
    Column {
        GooseListRow(title = GooseFormatter.zone(row.number), kind = GooseRowKind.Reading(GooseShown.Value(row.time)), detail = row.beats)
        GooseAmountBar(
            part = row.seconds.toDouble(), whole = row.whole.toDouble(), wholeName = row.time.text,
            modifier = Modifier.padding(bottom = GooseSpacing.S16), domain = GooseTheme.tokens.strain, width = GooseTrackWidth.Full, spoken = "",
        )
    }
}

private fun activity(page: StrainPage, actions: StrainActions): GooseSection {
    val title = "Activity"
    val day = page.read.answer
    val add = GooseAction("Add session", enabled = day != null, run = actions.addSession)
    if (day == null) return GooseSection(title, action = add, icon = GooseIcon.Plus, above = {
        if (page.hasFailed) GooseText(GooseMissing.NotLoaded.text, GooseType.Body) else GoosePlaceholder(width = 104.dp)
    }) {}
    val running = page.running?.takeIf { page.isToday }
    val isEmpty = day.sessions.isEmpty() && running == null
    val none: @Composable () -> Unit = { GooseText(if (page.isToday) "No sessions today" else "No sessions on this day", GooseType.Body) }
    return GooseSection(
        title, count = day.sessions.size.takeIf { !isEmpty }, action = add, icon = GooseIcon.Plus, above = none.takeIf { isEmpty },
    ) {
        if (running != null) {
            GooseListRow(title = running, kind = GooseRowKind.Link(), modifier = Modifier.testTag("strain.running"), detail = "In progress", open = actions.openLive)
        }
        for (session in day.sessions) {
            GooseListRow(
                title = session.name, kind = GooseRowKind.Value(session.strain),
                detail = GooseFormatter.sessionThatDay(
                    session.row.startTs, session.row.endTs, session.energy?.readout, session.row.maxHr?.toDouble(), page.zone,
                ),
                open = { actions.openSession(session.row) },
            )
        }
    }
}

// ---- The day ----

private fun theDay(page: StrainPage, actions: StrainActions): GooseSection {
    val day = page.read.answer
    val hasSessions = day?.sessions?.isNotEmpty() == true
    return GooseSection("The day", above = { TheLine(page) }) {
        SumRow(page, "Active time", day?.active, GooseMissing.NotLogged) { GooseFormatter.duration(it.value) }
        SumRow(
            page, "Session energy", day?.energy, if (hasSessions) GooseMissing.NotMeasured else GooseMissing.NotLogged,
            detail = GooseFormatter.source(GooseValueSource.WhoopImport).takeIf { day?.energy?.isImported == true },
        ) { GooseFormatter.energy(it.value, estimated = it.isEstimated) }
        val peak = day?.peak
        GooseListRow(
            title = "Peak heart rate", detail = peak?.name,
            kind = GooseRowKind.Reading(
                peak?.row?.maxHr?.let { GooseShown.Value(GooseFormatter.heartRate(it.toDouble())) }
                    ?: missing(page, if (hasSessions) GooseMissing.NotEnoughHeartRate else GooseMissing.NotLogged),
            ),
        )
        GooseListRow(
            title = "Steps",
            kind = GooseRowKind.Reading(day?.steps?.let { GooseShown.Value(GooseFormatter.steps(it)) } ?: missing(page, GooseMissing.NotMeasured)),
        )
        SumRow(page, "Distance", day?.metres, GooseMissing.NotMeasured) { GooseFormatter.distance(it.value, page.miles) }
        val doses = day?.doses
        GooseListRow(
            title = "Doses", detail = doses?.takeIf { it.isNotEmpty() }?.let { GooseFormatter.fromTo(it.first(), it.last(), page.zone) },
            kind = when {
                day == null -> GooseRowKind.Value(page.waiting)
                doses == null -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
                else -> GooseRowKind.Link(if (doses.isEmpty()) "None" else GooseFormatter.dosesTaken(doses.size))
            },
            open = actions.openDoses.takeIf { doses != null },
        )
    }
}

private fun missing(page: StrainPage, reason: GooseMissing): GooseShown =
    if (page.read.answer == null) page.waiting else GooseShown.Missing(reason)

/** A sum over the day's sessions, and how many it rests on. */
@Composable
private fun SumRow(
    page: StrainPage,
    title: String,
    sum: GooseSessionSum?,
    none: GooseMissing,
    detail: String? = null,
    write: (GooseSessionSum) -> GooseReadout,
) = GooseListRow(
    title = title, detail = detail ?: sum?.let { GooseFormatter.inSessions(it.count) },
    kind = GooseRowKind.Reading(sum?.let { GooseShown.Value(write(it)) } ?: missing(page, none)),
)

/** The strain as it climbed, with the sessions under it. */
@Composable
private fun TheLine(page: StrainPage) {
    val day = page.read.answer
    val effort = day?.effort
    val logicalWindow = remember(page.day, page.zone) { BiologicalDayWindow.of(page.day, page.zone) }
    val end = remember(page.day, page.zone, effort?.windowStart) {
        if (effort?.windowStart == logicalWindow.startEpochSec) logicalWindow.endEpochSec
        else page.day.plusDays(1).atStartOfDay(page.zone).toEpochSecond()
    }
    when {
        page.hasFailed -> GooseText(GooseMissing.NotLoaded.text, GooseType.Body)
        day == null -> GoosePlaceholder(width = 104.dp)
        StrainWords.hasLine(day) && effort != null && end > effort.windowStart -> {
            val points = remember(day) { day.line }
            val present = page.now.takeIf { page.isToday }
            val start = effort.windowStart
            edgeToEdge {
                GooseStack(
                    axis = GooseChartAxis.Clock(start, end, page.zone), beams = listOfNotNull(present?.let { GooseBeam.now(it) }),
                    spoken = "Strain through the day",
                    events = {
                        GooseEventLine(
                            day.sessions.map { GooseEvent(it.row.startTs, GooseEvent.Kind.Session(it.name), until = it.row.endTs) }, start, end,
                        )
                    },
                ) {
                    GooseDayLine(
                        lines = listOf(GooseDayLineSeries(name = null, readings = points, colour = GooseColorRole.Strain)), unit = "Strain, 0 to 21",
                        start = start, end = end, zone = page.zone, guide = { GooseFormatter.scaleEnd(it, unit = "").text },
                        read = { moment -> strainAt(moment, points) }, emptyReason = GooseMissing.NotEnoughHeartRate, scale = 0.0..21.0,
                        valuesAtLeft = true, now = present,
                    )
                }
            }
        }
        day.strain != null ->
            GooseText("The strain of this day was imported as one number, so there is no line through the day.", GooseType.Body)
        else -> GooseText(GooseMissing.NotEnoughHeartRate.text, GooseType.Body)
    }
}

/** The total that stood at [moment]. */
private fun strainAt(moment: Long, points: List<GooseDayLineReading>): List<Pair<String, GooseShown>> =
    points.lastOrNull { it.at <= moment }?.value?.let { listOf("" to GooseShown.Value(GooseFormatter.strain(it))) }.orEmpty()

// ---- Earlier sessions and other pages ----

private fun earlier(page: StrainPage, actions: StrainActions): GooseSection {
    val title = "Earlier sessions"
    val day = page.read.answer ?: return waiting(title, page)
    return GooseSection(title) {
        for (session in day.earlier) {
            GooseListRow(
                title = session.name, kind = GooseRowKind.Value(session.strain),
                detail = GooseFormatter.session(session.row.startTs, session.minutes, energy = null, zone = page.zone, today = page.today),
                open = { actions.openSession(session.row) },
            )
        }
        val newest = (day.sessions + day.earlier).firstOrNull()?.row
        val openAll = actions.openAll
        GooseListRow(
            title = "All sessions", kind = GooseRowKind.Link(if (day.inLast30Days == 0) "None" else day.inLast30Days.toString()),
            detail = "Last 30 days", open = if (openAll == null || newest == null) null else ({ openAll(newest) }),
        )
    }
}

private fun related(page: StrainPage, actions: StrainActions, openSource: () -> Unit): GooseSection {
    val day = page.read.answer
    return GooseSection("Related") {
        GooseListRow(title = "Timeline", kind = GooseRowKind.Link(), detail = "Heart rate and doses through the day", open = actions.openTimeline)
        GooseListRow(
            title = "Live heart rate", kind = GooseRowKind.Link(), detail = (page.strap?.state ?: GooseStrapState.NonePaired).text,
            open = actions.openLiveHeartRate,
        )
        GooseListRow(
            title = "Heart rate zones", kind = GooseRowKind.Link(),
            detail = day?.zones?.let { GooseFormatter.highestHeartRate(it.maxHr) } ?: "Set your age in Profile", open = actions.openProfile,
        )
        day?.let(StrainWords::source)?.let {
            GooseListRow(
                title = "Where this came from", kind = GooseRowKind.Link(), detail = it,
                note = GooseMissing.BeingWorkedOut.text.takeIf { day.row?.scoresBeingWorkedOut == true },
                open = openSource,
            )
        }
    }
}

@Composable
private fun StrainSourceSheet(day: StrainDay, source: String, page: StrainPage, close: () -> Unit) {
    GooseSheet(title = "Where this came from", dismiss = close, footer = {}) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S40)) {
            GooseRows(inSheet = true) {
                GooseListRow(
                    title = GooseFormatter.shortDate(page.day, page.today), kind = GooseRowKind.Fact(), detail = source,
                    note = GooseMissing.BeingWorkedOut.text.takeIf { day.row?.scoresBeingWorkedOut == true }, inSheet = true,
                )
            }
            GooseText(
                if (StrainWords.hasLine(day)) "Goose worked this day's strain out from the heart rate on this phone."
                else "This day's strain came as one number, without a line through the day.",
                GooseType.Body,
            )
        }
    }
}
