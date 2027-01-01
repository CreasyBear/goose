package com.noop.ui.biohack

import com.noop.biohack.pk.DoseUnit
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.DoseEvent
import com.noop.biohack.DoseStack
import com.noop.core.runCatchingCancellable
import com.noop.core.takesSite
import com.noop.data.JournalStore
import com.noop.domain.nightAfterDose
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.journal.weekCount
import com.noop.ui.presenter.JournalPresenter
import androidx.compose.foundation.lazy.LazyListScope
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.data.InjectionSiteCode
import com.noop.data.SchedulePhaseReads
import com.noop.data.SiteRotationStatusDto
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.ProgramCard
import com.noop.ui.designsystem.signal
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.designsystem.instruments.GooseProgramHorizon
import com.noop.ui.designsystem.instruments.GooseSiteMatrix
import com.noop.ui.designsystem.instruments.ProgramHorizonMarkerSpec
import com.noop.ui.designsystem.instruments.ProgramHorizonSpec
import com.noop.ui.designsystem.instruments.ProgramPhaseBandSpec
import com.noop.ui.designsystem.instruments.ProgramPhaseKind
import com.noop.ui.journal.JournalFormat
import com.noop.ui.journal.JournalPage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.exp

internal data class StackMember(val original: DoseEvent, val current: DoseEvent?)
internal data class StackVisit(val stack: DoseStack, val epoch: Long)
internal data class StackDetail(
    val visit: StackVisit,
    val members: List<StackMember>,
    val visits: List<StackVisit>,
    val nightRhr: Map<LocalDate, Int>?,
)

@Composable
internal fun StackDetailScreen(
    id: String,
    onBack: () -> Unit,
    onStack: (String) -> Unit,
    onDose: (String, Long) -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val zone = remember { ZoneId.systemDefault() }
    val journalRevision by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val coreRevision by JournalStore.coreDataRevisions.collectAsStateWithLifecycle()
    var retry by remember { mutableIntStateOf(0) }
    var read by remember(id) { mutableStateOf<Result<StackDetail?>?>(null) }
    LaunchedEffect(id, zone, journalRevision, coreRevision, retry) {
        read = runCatchingCancellable {
            JournalPresenter.loadStackDetail(context, id, zone)?.let { data ->
                StackDetail(
                    visit = StackVisit(data.stack, data.anchorDose.takenAtEpochSec),
                    members = data.members.map { (orig, cur) -> StackMember(orig, cur) },
                    visits = data.visits.map { (st, ep) -> StackVisit(st, ep) },
                    nightRhr = data.nightRhr,
                )
            }
        }
    }
    val detail = read?.getOrNull()
    if (detail != null) {
        StackDetailContent(detail, zone, onBack, onStack, onDose)
    } else {
        val listState = rememberLazyListState()
        Column(Modifier.fillMaxSize().background(tokens.surfaceCanvas).statusBarsPadding()) {
            GooseBar(
                mode = BarMode.Top(Action("back_stack", "Back")),
                title = Core14Type.Title("Stack", sizeSp = 22),
                leading = {},
                trailing = {},
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                send = { onBack() },
            )
            GooseScreen(ScreenMode.Utility, listState) {
                item(key = "stack_status") {
                    GooseSurface(
                        tier = Tier.Slab,
                        wash = Wash.None,
                        cornerMark = false,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    ) {
                        when {
                            read == null -> GooseState(StateSpec(StateSpec.Kind.Loading, "Loading stack…")) {}
                            read?.isFailure == true -> GooseState(StateSpec(StateSpec.Kind.ErrorRetry, "Couldn’t load stack", Action("retry", "Retry"))) { retry++ }
                            else -> GooseState(StateSpec(StateSpec.Kind.Empty, "This stack is no longer logged.")) {}
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StackDetailContent(
    detail: StackDetail,
    zone: ZoneId,
    onBack: () -> Unit,
    onStack: (String) -> Unit,
    onDose: (String, Long) -> Unit,
) {
    val dates = rememberGooseDateFormats()
    val visit = detail.visit
    val tokens = GooseTheme.tokens
    var nights by rememberSaveable(visit.stack.id) { mutableIntStateOf(30) }
    var log by rememberSaveable(visit.stack.id) { mutableStateOf(false) }
    var about by rememberSaveable(visit.stack.id) { mutableStateOf(false) }
    var chosenNight by rememberSaveable(visit.stack.id) { mutableStateOf<Long?>(null) }
    var scrubEpochMs by rememberSaveable(visit.stack.id, nights) { mutableStateOf<Long?>(null) }
    val end = nightAfterDose(visit.epoch, zone)
    val start = end.minusDays(nights - 1L)
    val byNight = remember(detail.visits, start, zone) {
        detail.visits.groupBy { nightAfterDose(it.epoch, zone) }.filterKeys { it in start..end }
    }
    val closeLog = { log = false; chosenNight = null }
    BackHandler(enabled = log, onBack = closeLog)
    val listState = rememberLazyListState()

    Column(Modifier.fillMaxSize().background(tokens.surfaceCanvas).statusBarsPadding()) {
        val headerTitle = if (log) "Stack log" else visit.stack.recipe.name
        val headerSub = if (log) visit.stack.recipe.name else formatDoseWhen(visit.epoch, zone)
        GooseBar(
            mode = BarMode.Top(Action("back", "Back")),
            title = Core14Type.Title(headerTitle, headerSub, sizeSp = 22),
            leading = {},
            trailing = {},
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
            send = { if (log) closeLog() else onBack() },
        )

        if (log) {
            val day = chosenNight?.let(LocalDate::ofEpochDay)
            val entries = detail.visits.filter { nightAfterDose(it.epoch, zone) in (day ?: start)..(day ?: end) }
            GooseScreen(ScreenMode.Utility, listState) {
                item(key = "stack_history") {
                    GooseSurface(
                        tier = Tier.Slab,
                        wash = Wash.None,
                        cornerMark = false,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
                            GooseRow(RowSpec(RowSpec.Mode.Compact, "Stack history", accessory = RowSpec.Accessory.Value("$nights nights")), {}, {}) {}
                            GooseRow(RowSpec(RowSpec.Mode.Compact, "Logged stacks", accessory = RowSpec.Accessory.Value(entries.size.toString())), {}, {}) {}
                            GooseRow(
                                RowSpec(
                                    RowSpec.Mode.Compact,
                                    if (day == null) "Period" else "Night ending",
                                    accessory = RowSpec.Accessory.Value(day?.let(dates::dayMonth) ?: "${dates.dayMonth(start)} – ${dates.dayMonth(end)}"),
                                ),
                                leading = {}, trailing = {}, send = {},
                            )
                        }
                    }
                }
                item(key = "stack_entries") {
                    GooseSurface(
                        tier = Tier.Slab,
                        wash = Wash.None,
                        cornerMark = false,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
                            for (entry in WeekEntryPage(entries, chosenNight, "Entries")) {
                                GooseRow(
                                    RowSpec(
                                        mode = RowSpec.Mode.Standard,
                                        title = formatDoseWhen(entry.epoch, zone),
                                        subtitle = "Version ${entry.stack.version}",
                                        accessory = RowSpec.Accessory.Value(weekCount(entry.stack.memberIds.size, "member")),
                                        action = Action("visit_${entry.stack.id}", entry.stack.recipe.name),
                                    ),
                                    leading = {}, trailing = {},
                                    send = { if (entry.stack.id == visit.stack.id) closeLog() else onStack(entry.stack.id) },
                                )
                            }
                        }
                    }
                }
            }
        } else {
            val measured = detail.nightRhr.orEmpty().filterKeys { it in start..end }
            val (withStack, withoutStack) = measured.entries.partition { it.key in byNight }
            val days = remember(start, nights) { List(nights) { start.plusDays(it.toLong()) } }
            val startMs = remember(start, zone) { start.atTime(12, 0).atZone(zone).toEpochSecond() * 1000L }
            val endMs = remember(end, zone, startMs) { maxOf(startMs + 86_400_000L, end.atTime(12, 0).atZone(zone).toEpochSecond() * 1000L) }
            val rhrMin = (measured.values.minOrNull() ?: 45) - 2
            val rhrMax = maxOf(rhrMin + 6, (measured.values.maxOrNull() ?: 80) + 2)
            val samples = remember(days, measured, zone) {
                days.map { d ->
                    val ms = d.atTime(12, 0).atZone(zone).toEpochSecond() * 1000L
                    PlotSpec.Sample(ms, measured[d]?.toDouble(), "RHR", "bpm")
                }
            }
            val markers = remember(byNight, zone) {
                byNight.keys.sorted().map { d ->
                    PlotSpec.VerticalMarker(d.atTime(12, 0).atZone(zone).toEpochSecond() * 1000L, null, Signal.Strain, dashed = true)
                }
            }

            GooseScreen(ScreenMode.Utility, listState) {
                item(key = "stack_tabs") {
                    GoosePill(
                        model = PillSpec(
                            kind = PillSpec.Kind.Segmented,
                            actions = listOf(Action("30", "30 nights"), Action("90", "90 nights")),
                            selectedId = nights.toString(),
                        ),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                        send = { ev ->
                            val sel = (ev.command as? Event.Command.Select)?.optionId?.toIntOrNull()
                            if (sel != null) nights = sel
                        },
                    )
                }
                item(key = "stack_logged") {
                    GooseSurface(
                        tier = Tier.Instrument,
                        wash = Wash.Hero(Signal.Strain),
                        cornerMark = false,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                        ) {
                            CoreText(
                                "STACK HISTORY \u00B7 $nights NIGHTS",
                                role = GooseType.DiagnosticsMono,
                                color = tokens.coreInkTertiary,
                            )
                            GooseRow(
                                RowSpec(RowSpec.Mode.Compact, "Logged stack", accessory = RowSpec.Accessory.Value("v${visit.stack.version}")),
                                leading = {}, trailing = {}, send = {},
                            )
                            GooseRow(
                                RowSpec(
                                    RowSpec.Mode.Compact,
                                    "As logged · ${formatDoseWhen(visit.epoch, zone)}",
                                    accessory = RowSpec.Accessory.Value("${detail.members.size} ${if (detail.members.size == 1) "member" else "members"}"),
                                ),
                                leading = {}, trailing = {}, send = {},
                            )
                            if (measured.isEmpty()) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Night resting HR", style = GooseType.Body.copy(color = tokens.contentSecondary))
                                    Text(
                                        if (detail.nightRhr == null) "Unavailable" else "No measured nights",
                                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                                    )
                                }
                            } else {
                                val hoveredDay = scrubEpochMs?.let { c ->
                                    days.minByOrNull { d -> abs(d.atTime(12, 0).atZone(zone).toEpochSecond() * 1000L - c) }
                                }
                                if (hoveredDay != null) {
                                    val rhrVal = measured[hoveredDay]?.let { "$it bpm" } ?: "No HR"
                                    val logsCount = byNight[hoveredDay].orEmpty().size
                                    Text(
                                        "${dates.dayMonth(hoveredDay)} · $rhrVal · ${weekCount(logsCount, "stack log")}",
                                        style = GooseType.AxisTabular.copy(color = tokens.contentPrimary),
                                    )
                                }
                                CoreText(
                                    "NIGHT RESTING HEART RATE · BPM",
                                    role = GooseType.DiagnosticsMono,
                                    color = tokens.coreInkTertiary,
                                )
                                Core21GraphWell(Modifier.fillMaxWidth(), recessed = true) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(GooseSpacing.S8),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
                                    ) {
                                        Column(
                                            Modifier.height(160.dp).padding(bottom = GooseSpacing.S16),
                                            verticalArrangement = Arrangement.SpaceBetween,
                                            horizontalAlignment = Alignment.End,
                                        ) {
                                            CoreText("$rhrMax", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary, maxLines = 1)
                                            CoreText("${(rhrMin + rhrMax) / 2}", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary, maxLines = 1)
                                            CoreText("$rhrMin", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary, maxLines = 1)
                                        }
                                        Box(Modifier.weight(1f)) {
                                            GoosePlot(
                                                model = PlotSpec(
                                                    mode = PlotSpec.Mode.Line,
                                                    domain = startMs..endMs,
                                                    lanes = listOf(PlotSpec.Lane("night_rhr", Signal.Strain, samples)),
                                                    cursor = scrubEpochMs,
                                                    spoken = "Night resting heart rate in bpm over $nights nights",
                                                    id = "stack_rhr_plot",
                                                    values = rhrMin.toDouble()..rhrMax.toDouble(),
                                                    height = 160.dp,
                                                    markers = markers,
                                                    axisFormat = PlotSpec.AxisFormat.CalendarDays,
                                                    pinCursorOnRelease = true,
                                                ),
                                                twin = {},
                                                send = { ev -> if (ev.command is Event.Command.Scrub) scrubEpochMs = ev.command.epochMs },
                                            )
                                        }
                                    }
                                }
                                val openDay = hoveredDay ?: end
                                if (byNight[openDay].orEmpty().isNotEmpty() || byNight.isNotEmpty()) {
                                    GoosePill(
                                        model = PillSpec(kind = PillSpec.Kind.Chip, actions = listOf(Action("open_entries", "Open entries ›"))),
                                        send = {
                                            chosenNight = openDay.toEpochDay()
                                            log = true
                                        },
                                    )
                                }
                            }
                            GooseRow(
                                model = RowSpec(
                                    mode = RowSpec.Mode.StatColumns,
                                    columns = listOf(
                                        RowSpec.Stat("WITH STACK", withStack.size.toString()),
                                        RowSpec.Stat("NO STACK", withoutStack.size.toString()),
                                        RowSpec.Stat("NO HR", if (detail.nightRhr == null) "—" else (nights - measured.size).toString()),
                                    ),
                                ),
                                leading = {}, trailing = {}, send = {},
                            )
                        }
                    }
                }
                item(key = "stack_members") {
                    GooseSurface(
                        tier = Tier.Slab,
                        wash = Wash.None,
                        cornerMark = false,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
                            for (member in WeekEntryPage(detail.members, visit.epoch, "Members")) {
                                val current = member.current
                                val subtitle = when {
                                    current == null -> "Removed from journal"
                                    current.takenAtEpochSec != member.original.takenAtEpochSec || formatConsumerDoseTitle(current) != formatConsumerDoseTitle(member.original) ->
                                        "Now " + formatConsumerDoseTitle(current) + " · " + formatDoseWhen(current.takenAtEpochSec, zone)
                                    else -> formatDoseWhen(current.takenAtEpochSec, zone)
                                }
                                GooseRow(
                                    RowSpec(
                                        mode = RowSpec.Mode.Standard,
                                        title = formatConsumerDoseTitle(member.original),
                                        subtitle = subtitle,
                                        accessory = if (current != null) RowSpec.Accessory.Chevron else RowSpec.Accessory.None,
                                        action = current?.let { Action("member_${it.id}", member.original.compoundName) },
                                    ),
                                    leading = {}, trailing = {},
                                    send = {
                                        current?.let { dose ->
                                            onDose(dose.id, Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate().toEpochDay())
                                        }
                                    },
                                )
                            }
                            GooseRow(
                                RowSpec(
                                    mode = RowSpec.Mode.Compact,
                                    title = "Stack log",
                                    subtitle = "${dates.dayMonth(start)} – ${dates.dayMonth(end)}",
                                    accessory = RowSpec.Accessory.Value(weekCount(byNight.values.sumOf { it.size }, "log")),
                                    action = Action("open_log", "Stack log"),
                                ),
                                leading = {}, trailing = {}, send = { log = true },
                            )
                            GooseRow(
                                RowSpec(
                                    mode = RowSpec.Mode.Compact,
                                    title = "About this comparison",
                                    disclosureDetail = if (detail.members.count { it.current?.takenAtEpochSec == visit.epoch } > 1) {
                                        "Counts use resting HR nights; co-logged members share nights."
                                    } else {
                                        "Counts use resting HR nights; nights without a stack log can include solo doses."
                                    },
                                    action = Action("toggle_about", "About"),
                                ),
                                leading = {}, trailing = {}, send = { about = !about },
                            )
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ Program Detail (Door 2)

/**
 * Door 2's Program Detail: the program's card, its 84-day Core-21 **GooseProgramHorizon** powered by Swift
 * `CoreBiohack.programHorizon` + `CoreBiohack.programHorizonDraftPreview`, the `vs 14d Baseline` rollup with weight Δ,
 * the 90-day adherence heatmap, the 6-zone **GooseSiteMatrix** powered by `CoreBiohack.siteRotation`, and active vials.
 */
internal fun LazyListScope.programDetailItems(
    programId: String,
    src: JournalPage.JournalSource,
    schedules: List<DoseSchedule>,
    compounds: List<PkCompoundSpec>,
    doses: List<DoseEvent>,
    onBack: () -> Unit,
    onOpenDay: (LocalDate) -> Unit,
    onReconstitute: () -> Unit,
    onEditSchedule: (() -> Unit)? = null,
    onOpenCalendar: (() -> Unit)? = null,
) {
    val door2 = JournalPage
    val card = door2.programCards(src).firstOrNull { it.id == programId }
    val schedule = schedules.firstOrNull { it.id == programId || it.programId == programId }
    val spec = schedule?.let { s -> compounds.firstOrNull { door2.canonical(it.id) == door2.canonical(s.compoundId) } }
    val programCompounds = buildSet {
        schedule?.compoundId?.let { add(door2.canonical(it)) }
        src.due.filter { it.id.contains(programId) }.forEach { g -> g.items.forEach { add(door2.canonical(it.compoundId)) } }
    }
    item(key = "program_back", contentType = "door2_door") {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GoosePill(PillSpec(PillSpec.Kind.Chip, listOf(Action("program.back", "‹ Programs")), singleLine = true)) { onBack() }
            if (onEditSchedule != null) {
                GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("program.edit_schedule", "Edit schedule")), singleLine = true)) { onEditSchedule() }
            }
        }
    }
    if (card == null) {
        item(key = "program_missing", contentType = "empty") {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                GooseState(StateSpec(StateSpec.Kind.Empty, "This program is no longer active.")) {}
            }
        }
        return
    }
    item(key = "program_hero_b", contentType = "door2_program_hero") {
        val tokens = GooseTheme.tokens
        val adh = src.adherence
        val ratioCompact = door2.adherenceRatioText(adh, spaced = false)
        val ratioSpaced = door2.adherenceRatioText(adh, spaced = true)
        val missedDay = adh?.days?.filter { it.stateCode == com.noop.data.AdherenceState.MISSED }?.maxByOrNull { it.dayIso }
        val cadenceText = schedule?.steps?.firstOrNull()?.let { st ->
            val clock = JournalFormat.clock(schedule.startEpochSec, src.zone)
            if (st.intervalHours >= 168.0) "Weekly · $clock" else "Daily · $clock"
        } ?: "—"
        val routeText = (schedule?.route ?: spec?.defaultRoute)?.let {
            if (it == com.noop.biohack.pk.Route.SUBCUTANEOUS) "SC only" else it.label
        } ?: "—"
        // The step in force is the core's. It answers for today, so a past day's missed dose is not given an amount.
        val step = src.schedules.firstOrNull { it.id == schedule?.id }
        val activeDoseText = step?.stepDose?.let { if (schedule?.route == com.noop.biohack.pk.Route.SUBCUTANEOUS) "$it SC" else it }
        val titleWithDose = if (activeDoseText != null && card.title.contains("Semaglutide", ignoreCase = true)) {
            "Semaglutide SC ${activeDoseText.removeSuffix(" SC").trim()}"
        } else if (activeDoseText != null && !card.title.contains(activeDoseText.substringBefore(" "))) {
            "${card.title} $activeDoseText"
        } else card.title
        Column(
            Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText(card.kind.spoken.uppercase(), role = GooseType.DiagnosticsMono, color = tokens.sigSema)
                CoreText(titleWithDose, role = GooseType.SectionHeading, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                step?.stepProgress?.let { CoreText(it, role = GooseType.Caption, color = tokens.contentSecondary) }
            }
            GooseSurface(tier = Tier.Instrument, wash = Wash.Hero(Signal.Sema), cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            CoreText(cadenceText.uppercase(), role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                                GooseDotMatrixText(
                                    text = ratioCompact ?: card.adherencePercent?.let { "$it%" } ?: "—",
                                    style = GooseType.HeroTile,
                                    color = tokens.contentPrimary,
                                    semanticText = "${card.title} doses",
                                )
                                CoreText("doses", role = GooseType.Caption, color = tokens.coreInkTertiary)
                            }
                        }
                        if (missedDay != null) {
                            GoosePill(
                                PillSpec(
                                    PillSpec.Kind.Chip,
                                    listOf(Action("prog_missed_chip", "${JournalFormat.monthDay(LocalDate.parse(missedDay.dayIso))} missed", selected = true, enabled = false)),
                                    dot = Signal.Sema,
                                    singleLine = true,
                                ),
                            ) {}
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                        Column(Modifier.weight(1f)) {
                            CoreText("90D WINDOW", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                            CoreText(ratioSpaced ?: "—", role = GooseType.AxisTabular, color = tokens.contentPrimary)
                        }
                        Column(Modifier.weight(1f)) {
                            CoreText("CADENCE", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                            CoreText(cadenceText, role = GooseType.AxisTabular, color = tokens.contentPrimary)
                        }
                        Column(Modifier.weight(1f)) {
                            CoreText("ROUTE", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                            CoreText(routeText, role = GooseType.AxisTabular, color = tokens.sigSema)
                        }
                    }
                    ProgramHorizonCoreBlock(programId = programId, schedule = schedule, spec = spec, doses = doses, src = src, embedded = true)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8), verticalAlignment = Alignment.CenterVertically) {
                        CoreText("Solid past · Dashed future · Rose dip = missed slot", role = GooseType.DiagnosticsMono, modifier = Modifier.weight(1f), color = tokens.coreInkTertiary, maxLines = 2)
                        CoreText("84d", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary, maxLines = 1)
                    }
                }
            }
            if (missedDay != null) {
                val missedDate = LocalDate.parse(missedDay.dayIso)
                GooseSurface(tier = Tier.Slab, wash = Wash.Active(Signal.Sema), cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        CoreText("PENDING SLOT · Dose-aligned", role = GooseType.DiagnosticsMono, color = tokens.sigSema)
                        val missedDow = missedDate.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US)
                        CoreText(
                            "$missedDow, ${JournalFormat.monthDay(missedDate)} · Scheduled dose",
                            role = GooseType.CardTitle,
                            color = tokens.contentPrimary,
                            weight = FontWeight.SemiBold,
                        )
                        door2.missedDayByHand(src, missedDay)?.let {
                            CoreText(it, role = GooseType.Caption, color = tokens.contentSecondary)
                        }
                        if (schedule?.route == com.noop.biohack.pk.Route.SUBCUTANEOUS) {
                            CoreText("oral never satisfies SC", role = GooseType.Caption, color = tokens.contentSecondary)
                        }
                        GoosePill(
                            PillSpec(
                                PillSpec.Kind.Primary,
                                listOf(Action("review_missed_slot", "Review & log ${JournalFormat.monthDay(missedDate)} · Calendar")),
                                singleLine = true,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) { (onOpenCalendar ?: { onOpenDay(missedDate) })() }
                    }
                }
            }
            val allProgramVials = door2.vialLines(src).filter { programCompounds.isEmpty() || it.compoundId in programCompounds }
                .ifEmpty { door2.vialLines(src) }
            val hasLowVial = allProgramVials.any { "Low" in it.flags }
            val lotSubtitle = vialsInWords(allProgramVials)?.let { (title, left) -> "$title \u00B7 $left" } ?: "No vials with anything left"
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    GooseRow(
                        RowSpec(
                            RowSpec.Mode.Standard,
                            title = "Program vials",
                            subtitle = lotSubtitle,
                            accessory = RowSpec.Accessory.Value(if (hasLowVial) "LOW ›" else "Open ›"),
                            action = Action("prog_vial_lots", "Program vials"),
                        ),
                        leading = {}, trailing = {},
                    ) { onReconstitute() }
                    GooseRow(
                        RowSpec(
                            RowSpec.Mode.Standard,
                            title = "Phase schedule",
                            subtitle = "ON / CYCLE_OFF / WASHOUT",
                            accessory = RowSpec.Accessory.Value("84d"),
                        ),
                        leading = {}, trailing = {},
                    ) {}
                }
            }
        }
    }
    item(key = "program_site_matrix", contentType = "door2_site_matrix") {
        ProgramSiteRotationBlock(schedule = schedule, spec = spec, src = src)
    }
    item(key = "program_rollup", contentType = "door2_rollup") {
        JournalRollupList(door2.rollupLines(src.rollups.firstOrNull { it.programId == programId }))
    }
    item(key = "program_adherence", contentType = "door2_adherence") {
        var day by remember(programId) { mutableStateOf<LocalDate?>(null) }
        JournalAdherenceCalendar(
            src = src, grid = remember(src) { door2.adherenceGrid(src) }, selected = day,
            onSelectDay = { day = it }, onLogMissed = onOpenDay, onJumpToDay = onOpenDay,
        )
    }
    val vials = door2.vialLines(src).filter { programCompounds.isEmpty() || it.compoundId in programCompounds }
    if (vials.isNotEmpty()) {
        item(key = "program_vials", contentType = "door2_vials") { JournalVialBench(vials, onReconstitute = onReconstitute) }
    }
}

@Composable
private fun ProgramHorizonCoreBlock(
    programId: String,
    schedule: DoseSchedule?,
    spec: PkCompoundSpec?,
    doses: List<DoseEvent>,
    src: JournalPage.JournalSource,
    embedded: Boolean = false,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    var horizonSpec by remember(programId, schedule?.id, src.nowEpochSec) { mutableStateOf<ProgramHorizonSpec?>(null) }
    var summaryLine by remember(programId, schedule?.id, src.nowEpochSec) { mutableStateOf<String?>(null) }
    var loading by remember(programId, schedule?.id) { mutableStateOf(schedule != null && spec != null) }
    LaunchedEffect(programId, schedule?.id, spec?.id, src.nowEpochSec, doses.size) {
        if (schedule == null || spec == null) {
            horizonSpec = null
            summaryLine = null
            loading = false
            return@LaunchedEffect
        }
        loading = true
        val zoneRecord = CoreGooseWire.ZoneRecord.of(src.zone, Instant.ofEpochSecond(src.nowEpochSec))
        val today = JournalFormat.bioDay(src.nowEpochSec, src.zone)
        val fromDay = today.minusDays(28L)
        val toDay = fromDay.plusDays(84L)
        val dbPath = CoreBiohack.defaultDbPath(context.applicationContext)
        val coreHorizon = runCatchingCancellable {
            CoreBiohack.programHorizon(
                CoreBiohack.ProgramHorizonArgs(
                    dbPath = dbPath,
                    programId = programId,
                    scheduleId = schedule.id,
                    fromDayIso = fromDay.toString(),
                    toDayIso = toDay.toString(),
                    nowEpochSec = src.nowEpochSec,
                    stepSec = 3_600L,
                    zone = zoneRecord,
                ),
            )
        }.getOrNull()
        val confirmed = doses.filter {
            JournalPage.canonical(it.compoundId) == JournalPage.canonical(spec.id) && it.takenAtEpochSec <= src.nowEpochSec
        }
        val preview = runCatchingCancellable {
            CoreBiohack.programHorizonDraftPreview(
                zone = zoneRecord,
                scheduleJson = CoreGooseWire.encode(CoreGooseWire.ScheduleRecord.of(schedule)),
                confirmedDosesJson = JournalPage.dosesToCoreJson(confirmed),
                fromDayIso = fromDay.toString(),
                toDayIso = toDay.toString(),
                asOfEpochSec = src.nowEpochSec,
                stepSec = 3_600L,
            )
        }.getOrNull()
        val phaseDays = runCatchingCancellable {
            SchedulePhaseReads.load(dbPath, schedule, fromDay, toDay, src.nowEpochSec, src.zone)
        }.getOrDefault(emptyList())
        horizonSpec = preview?.let {
            JournalPage.programHorizonSpecFromPreview(
                id = "door2.horizon.$programId",
                title = JournalPage.shortName(spec.id),
                preview = it,
                asOfEpochSec = src.nowEpochSec,
                zone = src.zone,
                phaseDays = phaseDays,
            )
        }
        val schedWire = coreHorizon?.schedules?.firstOrNull { it.scheduleId == schedule.id }
            ?: coreHorizon?.schedules?.firstOrNull()
        // What the core says of the saved program wins, its absences too: the draft preview fills nothing in for it.
        val peakVal = if (schedWire != null) schedWire.overallPeakCanonical else preview?.overallPeakCanonical
        val troughVal = if (schedWire != null) schedWire.overallTroughCanonical else preview?.overallTroughCanonical
        val unit = (schedWire?.displayUnit ?: preview?.displayUnit)?.let { DoseUnit.fromCode(it)?.symbol }
            ?: spec.defaultDose.unit.symbol
        val adh = coreHorizon?.programAdherencePct?.let { "${JournalFormat.number(it, 0)}% adherence" }
        summaryLine = listOfNotNull(
            peakVal?.let { "Peak ${JournalFormat.level(it)} $unit" },
            troughVal?.let { "Trough ${JournalFormat.level(it)} $unit" },
            schedWire?.dosesLeftOut?.text,
            adh,
        ).joinToString(" · ").ifBlank { null }
        loading = false
    }
    if (embedded) {
        when {
            horizonSpec != null -> GooseProgramHorizon(horizonSpec!!)
            loading -> CoreText("Loading 84-day horizon…", size = 12, color = tokens.contentSecondary)
            else -> CoreText("No kinetic curve for this program on this device yet.", size = 12, color = tokens.contentSecondary)
        }
        return
    }
    GooseSurface(
        tier = Tier.Instrument, wash = Wash.None, cornerMark = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    ) {
        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            CoreText("Horizon · 84-day trajectory", size = 13, color = tokens.coreMeta)
            when {
                horizonSpec != null -> {
                    GooseProgramHorizon(horizonSpec!!)
                    summaryLine?.let { CoreText(it, size = 13, color = tokens.contentPrimary) }
                }
                loading -> CoreText("Loading 84-day horizon…", size = 13, color = tokens.contentSecondary)
                else -> CoreText(
                    "No kinetic curve for this program on this device yet.", size = 13, color = tokens.contentSecondary,
                )
            }
        }
    }
}

@Composable
private fun ProgramSiteRotationBlock(
    schedule: DoseSchedule?,
    spec: PkCompoundSpec?,
    src: JournalPage.JournalSource,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val route = schedule?.route ?: spec?.defaultRoute ?: return
    if (!route.takesSite) return
    val compoundId = schedule?.compoundId ?: spec?.id ?: return
    val explicitAllowedSites = remember(schedule?.id) {
        listOf(
            InjectionSiteCode.ABDOMEN_UR,
            InjectionSiteCode.ABDOMEN_UL,
            InjectionSiteCode.ABDOMEN_LR,
            InjectionSiteCode.ABDOMEN_LL,
            InjectionSiteCode.RIGHT_QUAD,
            InjectionSiteCode.LEFT_QUAD,
        )
    }
    val fixtureStatus = remember(src.siteRings, compoundId) {
        src.siteRings.firstOrNull { JournalPage.canonical(it.compoundId) == JournalPage.canonical(compoundId) }
            ?.let(JournalPage::ringToStatus)
    }
    var rotation by remember(compoundId, src.nowEpochSec) { mutableStateOf<SiteRotationStatusDto?>(fixtureStatus) }
    var selectedSite by remember(compoundId) { mutableStateOf<InjectionSiteCode?>(null) }
    var showSheet by remember(compoundId) { mutableStateOf(false) }
    LaunchedEffect(compoundId, route, src.nowEpochSec, explicitAllowedSites) {
        val loaded = runCatchingCancellable {
            CoreBiohack.siteRotation(
                dbPath = CoreBiohack.defaultDbPath(context.applicationContext),
                zone = CoreGooseWire.ZoneRecord.of(src.zone, Instant.ofEpochSecond(src.nowEpochSec)),
                compoundId = compoundId,
                route = route,
                policy = null,
                allowedSites = explicitAllowedSites,
                nowEpochSec = src.nowEpochSec,
                cooldownDays = 7,
            )
        }.getOrNull()
        if (loaded != null) rotation = loaded
    }
    val matrixSpec = remember(rotation, selectedSite, explicitAllowedSites) {
        JournalPage.siteMatrixSpec(
            status = rotation,
            allowedSites = explicitAllowedSites,
            selectedSite = selectedSite,
        )
    }
    val recSite = selectedSite ?: rotation?.recommendedSite
    val recLabel = recSite?.let(JournalPage::siteLabel) ?: "Pick site"
    val recDays = recSite?.let { rotation?.daysSinceBySite?.get(it.name) }
    GooseSurface(
        tier = Tier.Slab, wash = Wash.None, cornerMark = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    ) {
        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) { showSheet = true },
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                CoreText("Site rotation", size = 13, color = tokens.coreMeta)
                CoreText(
                    if (recDays != null) "Next · $recLabel (${recDays}d) ›" else "Next · $recLabel ›",
                    size = 13,
                    color = tokens.sigMint,
                )
            }
            GooseSiteMatrix(matrixSpec) { _ ->
                showSheet = true
            }
        }
    }
    if (showSheet) {
        SiteRotationOverlay(
            status = rotation,
            initialSelectedSite = recSite,
            allowedSites = explicitAllowedSites,
            onDismiss = { showSheet = false },
        )
    }
}

