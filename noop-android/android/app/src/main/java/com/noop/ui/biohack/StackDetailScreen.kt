package com.noop.ui.biohack

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.NoopApplication
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseStack
import com.noop.biohack.pk.DoseNight
import com.noop.core.CoreDailyRows
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.prefs.TemperatureUnit
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.goose.ChartMarker
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.recovery.VitalRangeMath
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.designsystem.weekCount
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class StackMember(val original: DoseEvent, val current: DoseEvent?)
internal data class StackVisit(val stack: DoseStack, val epoch: Long)
internal data class StackDetail(
    val visit: StackVisit,
    val members: List<StackMember>,
    val visits: List<StackVisit>,
    val nightRhr: Map<LocalDate, Int>?,
)

private suspend fun loadStack(context: Context, id: String, zone: ZoneId): StackDetail? = withContext(Dispatchers.IO) {
    val store = BiohackStoreProvider.get(context)
    val first = store.originalDose(id) ?: return@withContext null
    val stack = first.stack ?: return@withContext null
    val live = store.listAllDoses().associateBy { it.id }
    val members = stack.memberIds.map { memberId -> StackMember(requireNotNull(store.originalDose(memberId)), live[memberId]) }
    if (members.none { it.current != null }) return@withContext null
    val visits = live.values.mapNotNull { it.stack }.distinctBy { it.id }.filter { it.recipe.name == stack.recipe.name }
        .map { StackVisit(it, requireNotNull(store.originalDose(it.id)).takenAtEpochSec) }
        .sortedWith(compareByDescending<StackVisit> { it.epoch }.thenBy { it.stack.id })
    val end = DoseNight.wakeDate(first.takenAtEpochSec, zone)
    val device = (context.applicationContext as? NoopApplication)?.activeDeviceId.orEmpty()
    val rhr = runCatchingCancellable {
        CoreDailyRows.rows(end.minusDays(149).toString(), end.toString(), device)
            ?.mapNotNull { row -> row.restingHr?.takeIf { it > 0 }?.let { LocalDate.parse(row.day) to it } }?.toMap()
    }.getOrNull()
    StackDetail(StackVisit(stack, first.takenAtEpochSec), members, visits, rhr)
}

@Composable
internal fun StackDetailScreen(
    id: String,
    onBack: () -> Unit,
    onStack: (String) -> Unit,
    onDose: (String, Long) -> Unit,
) {
    val context = LocalContext.current
    val zone = ZoneId.systemDefault()
    val journalRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var retry by remember { mutableIntStateOf(0) }
    var read by remember(id) { mutableStateOf<Result<StackDetail?>?>(null) }
    LaunchedEffect(id, zone, journalRevision, coreRevision, retry) {
        read = runCatchingCancellable { loadStack(context, id, zone) }
    }
    val detail = read?.getOrNull()
    if (detail != null) {
        StackDetailContent(detail, zone, onBack, onStack, onDose)
    } else {
        GoosePageShell(title = "Stack", onBack = onBack) {
            item(key = "stack_status") {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.PageEdge)) {
                    when {
                        read == null -> Text("Loading stack…", style = GooseType.Body)
                        read?.isFailure == true -> GooseRecordRow("Couldn’t load stack", trailingText = "Retry", onClick = { retry++ })
                        else -> Text("This stack is no longer logged.", style = GooseType.Body)
                    }
                }
            }
        }
    }
}

private fun stackChart(
    detail: StackDetail,
    start: LocalDate,
    nights: Int,
    visitsByNight: Map<LocalDate, List<StackVisit>>,
    zone: ZoneId,
): GooseChartSeries {
    val days = List(nights) { start.plusDays(it.toLong()) }
    val history = detail.nightRhr.orEmpty().toSortedMap().map { (day, bpm) -> day to bpm.toDouble() }
    val metric = GooseMetricKey.RestingHr
    val series = GooseMetricSeriesLoader.buildChartSeries(
        metric = metric,
        range = if (nights == 90) GooseChartRange.D90 else GooseChartRange.D30,
        anchorDate = days.last(),
        zone = zone,
        revision = 0,
        rawPoints = history.map { (day, bpm) -> CoreRead.Point(day.toString(), bpm) },
        rawHistory = history,
        vitalRange = VitalRangeMath.evaluateSeries(metric, history, days, TemperatureUnit.CELSIUS),
        sourceIdentity = detail.visit.stack.id,
    )
    return series.copy(
        kicker = "DASHES · STACK LOGGED",
        title = "Night resting HR",
        restLegendText = null,
        supportsNudge = true,
        markers = series.points.mapNotNull { point ->
            visitsByNight[point.day]?.firstOrNull()?.let { visit ->
                ChartMarker(point.xFraction, visit.epoch, label = "", detailText = visit.stack.recipe.name)
            }
        },
    )
}

@Composable
internal fun StackDetailContent(
    detail: StackDetail,
    zone: ZoneId,
    onBack: () -> Unit,
    onStack: (String) -> Unit,
    onDose: (String, Long) -> Unit,
) {
    val dates = BindModelClock()
    val visit = detail.visit
    val tokens = GooseTheme.tokens
    var nights by rememberSaveable(visit.stack.id) { mutableIntStateOf(30) }
    var log by rememberSaveable(visit.stack.id) { mutableStateOf(false) }
    var about by rememberSaveable(visit.stack.id) { mutableStateOf(false) }
    var chosenNight by rememberSaveable(visit.stack.id) { mutableStateOf<Long?>(null) }
    val end = DoseNight.wakeDate(visit.epoch, zone)
    val start = end.minusDays(nights - 1L)
    val byNight = remember(detail.visits, start, zone) {
        detail.visits.groupBy { DoseNight.wakeDate(it.epoch, zone) }.filterKeys { it in start..end }
    }
    val closeLog = { log = false; chosenNight = null }
    BackHandler(enabled = log, onBack = closeLog)

    Column(Modifier.fillMaxSize().background(tokens.surfaceInstrument).navigationBarsPadding()) {
        val headerTitle = if (log) "Stack log" else visit.stack.recipe.name
        val headerSub = if (log) visit.stack.recipe.name else formatDoseWhen(visit.epoch, zone)
        if (log) {
            val day = chosenNight?.let(LocalDate::ofEpochDay)
            val entries = detail.visits.filter { DoseNight.wakeDate(it.epoch, zone) in (day ?: start)..(day ?: end) }
            GoosePageShell(title = headerTitle, subtitle = headerSub, onBack = closeLog) {
                item(key = "stack_history") {
                    GooseSection("Stack history", trailingDoor = "$nights nights") {
                        GooseKeyValueRow("Logged stacks", entries.size.toString())
                        GooseKeyValueRow(
                            key = if (day == null) "Period" else "Night ending",
                            value = day?.let(dates::dayMonth) ?: "${dates.dayMonth(start)} – ${dates.dayMonth(end)}",
                            showRule = false,
                        )
                    }
                }
                item(key = "stack_entries") {
                    GooseSection("Entries") {
                        for (entry in WeekEntryPage(entries, chosenNight, "Entries")) {
                            GooseRecordRow(
                                title = formatDoseWhen(entry.epoch, zone),
                                subtitle = "Version ${entry.stack.version}",
                                trailingText = weekCount(entry.stack.memberIds.size, "member"),
                                onClick = { if (entry.stack.id == visit.stack.id) closeLog() else onStack(entry.stack.id) },
                            )
                        }
                    }
                }
            }
        } else {
            val series = remember(detail, start, zone) { stackChart(detail, start, nights, byNight, zone) }
            val measured = detail.nightRhr.orEmpty().filterKeys { it in start..end }
            val (withStack, withoutStack) = measured.entries.partition { it.key in byNight }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                    Text(headerTitle, style = GooseType.HeaderTitle.copy(color = tokens.contentPrimary))
                    Text(headerSub, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                }
                GooseUnderlineTabs(listOf(30 to "30 nights", 90 to "90 nights"), nights, { nights = it })
                GooseSection(title = "Logged stack", trailingDoor = "Version ${visit.stack.version}") {
                    GooseKeyValueRow(
                        key = "As logged",
                        value = "${detail.members.size} ${if (detail.members.size == 1) "member" else "members"}",
                        delta = dates.dayMonth(end),
                    )
                    Spacer(Modifier.height(GooseSpacing.S8))
                    if (measured.isEmpty()) {
                        GooseKeyValueRow("Night resting HR", if (detail.nightRhr == null) "Unavailable" else "No measured nights")
                    } else {
                        GooseScrubbableChart(
                            series = series,
                            plotHeight = GoosePlotHeight.Compact,
                            showRangeStrip = false,
                            onJumpToDay = { chosenNight = it.toEpochDay(); log = true },
                            customReadoutFor = { _, point ->
                                val count = byNight[point.day].orEmpty().size
                                defaultScrubReadout(series, point).copy(
                                    contextLabel = weekCount(count, "stack log"),
                                    actionLabel = if (count > 0) "Open entries" else null,
                                )
                            },
                        )
                    }
                    Spacer(Modifier.height(GooseSpacing.S8))
                    GooseStatStrip(
                        listOf(
                            GooseStatCell("WITH STACK", withStack.size.toString(), "measured nights"),
                            GooseStatCell("NO STACK LOG", withoutStack.size.toString(), "measured nights"),
                            GooseStatCell("NO HR", if (detail.nightRhr == null) "—" else (nights - measured.size).toString(), "nights"),
                        ),
                        showTopRule = false,
                    )
                }
                GooseSection(title = "Members") {
                    for (member in WeekEntryPage(detail.members, visit.epoch, "Members")) {
                        val current = member.current
                        val subtitle = when {
                            current == null -> "Removed from journal"
                            current.takenAtEpochSec != member.original.takenAtEpochSec || formatConsumerDoseTitle(current) != formatConsumerDoseTitle(member.original) ->
                                "Now " + formatConsumerDoseTitle(current) + " · " + formatDoseWhen(current.takenAtEpochSec, zone)
                            else -> formatDoseWhen(current.takenAtEpochSec, zone)
                        }
                        GooseRecordRow(
                            title = formatConsumerDoseTitle(member.original),
                            subtitle = subtitle,
                            showChevron = current != null,
                            onClick = current?.let { dose -> { onDose(dose.id, Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate().toEpochDay()) } },
                        )
                    }
                    GooseRecordRow(
                        title = "Stack log",
                        subtitle = "${dates.dayMonth(start)} – ${dates.dayMonth(end)}",
                        trailingText = weekCount(byNight.values.sumOf { it.size }, "log"),
                        onClick = { log = true },
                    )
                    GooseRecordRow(
                        title = "About this comparison",
                        showChevron = false,
                        expanded = about,
                        onClick = { about = !about },
                    )
                    if (about) {
                        Text(
                            "Counts use nights with a resting HR measurement. A night without a stack log can include individual doses.",
                            style = GooseType.Caption, color = tokens.contentSecondary,
                        )
                        if (detail.members.count { it.current?.takenAtEpochSec == visit.epoch } > 1) {
                            Text(
                                "Members logged together share the same night. Their individual effects cannot be separated.",
                                style = GooseType.Caption, color = tokens.contentSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}
