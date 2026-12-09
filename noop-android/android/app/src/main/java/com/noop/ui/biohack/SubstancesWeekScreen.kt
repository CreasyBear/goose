package com.noop.ui.biohack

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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.biohack.PkActiveWindowSnapshot
import com.noop.biohack.pk.PkCurveResult
import com.noop.data.NamedWeekRange
import com.noop.data.readWeekLevels
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.GooseSnapshotKeyInputs
import com.noop.ui.designsystem.NamedWeek
import com.noop.ui.designsystem.NamedWeekHeader
import com.noop.ui.designsystem.NamedWeekPanel
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.designsystem.WeekLevel
import com.noop.ui.designsystem.weekCount
import com.noop.ui.designsystem.weekReadIsCurrent
import java.time.Instant
import java.time.LocalDate
import kotlin.math.roundToInt

internal fun weekLevels(snapshot: PkActiveWindowSnapshot, range: NamedWeekRange): List<WeekLevel> {
    val midnights = (0L..7L).map { range.monday.plusDays(it).atStartOfDay(range.zone).toEpochSecond() }
    return snapshot.activeCompounds.mapNotNull { item ->
        val samples = when (val curve = item.curve) {
            is PkCurveResult.SystemicMassCurve -> curve.points.map { it.epochSec to it.centralCanonical }
            is PkCurveResult.PhaseEnvelopeCurve -> curve.points.map { it.epochSec to it.centralCanonical }
            is PkCurveResult.EthanolBacCurve -> curve.points.map { it.epochSec to it.michaelisMentenGdL }
            else -> return@mapNotNull null
        }.filter { it.first in snapshot.windowStartEpochSec..snapshot.windowEndEpochSec }
        val peak = samples.maxOfOrNull { it.second }?.takeIf { it > 0 } ?: return@mapNotNull null
        val peaks = mutableMapOf<LocalDate, Double>()
        val points = samples.map { (ts, value) ->
            val date = Instant.ofEpochSecond(ts).atZone(range.zone).toLocalDate()
            val day = date.dayOfWeek.value - 1
            val fraction = (ts - midnights[day]).toFloat() / (midnights[day + 1] - midnights[day])
            peaks[date] = maxOf(peaks[date] ?: 0.0, value)
            Offset((day + fraction) / 7f, (value / peak).toFloat())
        }
        WeekLevel(
            compoundId = item.compoundId,
            name = formatConsumerCompoundName(item.compoundId, item.compoundName),
            points = points,
            peaks = peaks.mapValues { (_, value) ->
                when {
                    item.isEthanol -> "${formatBac2Dec(value)} g/dL"
                    item.isPhaseEnvelope -> "${(100 * value).roundToInt()}% phase"
                    else -> formatCanonicalForUnit(value, requireNotNull(item.displayUnit))
                }
            },
        )
    }
}

@Composable
internal fun SubstancesWeekScreen(
    week: NamedWeek?,
    range: NamedWeekRange,
    selected: LocalDate,
    today: LocalDate,
    inputs: GooseSnapshotKeyInputs,
    onSelect: (LocalDate) -> Unit,
    onBack: () -> Unit,
    onDose: (String, Long) -> Unit,
    onDay: (Long) -> Unit,
    onRetry: () -> Unit,
    headerSlot: @Composable () -> Unit = { NamedWeekHeader("Substances", selected, range, today, onSelect, onBack) },
    namedWeekChromeSlot: @Composable (levels: List<WeekLevel>, history: Boolean, onHistory: (Boolean) -> Unit, onRetry: () -> Unit) -> Unit = { lvls, history, onHistory, retry ->
        NamedWeekPanel(week, selected, today, true, onSelect, retry, history, onHistory, levels = lvls)
    },
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var levels by remember(range, inputs.readerScope, inputs.biohackGeneration) { mutableStateOf<List<WeekLevel>?>(emptyList()) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(owner, range, today, inputs, retry) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val end = minOf(range.endExclusiveSec - 1, Instant.now().epochSecond)
            val snapshot = readWeekLevels(context, range.startSec, end, range.monday, range.zone)
            if (inputs.weekReadIsCurrent()) levels = snapshot?.let { weekLevels(it, range) }
        }
    }
    SubstancesWeekContent(
        week = week,
        levels = levels,
        range = range,
        selected = selected,
        today = today,
        onSelect = onSelect,
        onBack = onBack,
        onDose = onDose,
        onDay = onDay,
        onRetry = { retry++; onRetry() },
        headerSlot = headerSlot,
        namedWeekChromeSlot = namedWeekChromeSlot,
    )
}

@Composable
internal fun SubstancesWeekContent(
    week: NamedWeek?,
    levels: List<WeekLevel>?,
    range: NamedWeekRange,
    selected: LocalDate,
    today: LocalDate,
    onSelect: (LocalDate) -> Unit,
    onBack: () -> Unit,
    onDose: (String, Long) -> Unit,
    onDay: (Long) -> Unit,
    onRetry: () -> Unit,
    headerSlot: @Composable () -> Unit = { NamedWeekHeader("Substances", selected, range, today, onSelect, onBack) },
    namedWeekChromeSlot: @Composable (levels: List<WeekLevel>, history: Boolean, onHistory: (Boolean) -> Unit, onRetry: () -> Unit) -> Unit = { lvls, history, onHistory, retry ->
        NamedWeekPanel(week, selected, today, true, onSelect, retry, history, onHistory, levels = lvls)
    },
) {
    val dates = BindModelClock()
    var history by rememberSaveable { mutableStateOf(false) }
    var showNights by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = showNights) { showNights = false }

    if (showNights && week != null) {
        GoosePageShell(
            title = "Nights after logged days",
            subtitle = dates.weekdayDayMonth(selected),
            onBack = { showNights = false },
        ) {
            item(key = "nights_rhr_comparison") {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.PageEdge)) {
                    Text("Resting heart rate · prior 8 weeks", style = GooseType.RowTitle)
                    Spacer(Modifier.height(GooseSpacing.S8))
                    val compounds = week.days[selected.dayOfWeek.value - 1].doses.distinctBy { it.compoundId }
                    for (dose in WeekEntryPage(compounds, selected.toEpochDay(), "Compounds")) {
                        val comparison = week.nightComparisons.getValue(dose.compoundId)
                        Text(formatConsumerCompoundName(dose.compoundId, dose.compoundName), style = GooseType.CardTitle)
                        val enough = comparison.loggedNights >= 5 && comparison.otherNights >= 5
                        fun rhr(value: Double?, count: Int): String {
                            val n = weekCount(count, "night")
                            return if (enough && value != null) "${formatPlotYTick(value, "bpm")} bpm · $n" else n
                        }
                        GooseKeyValueRow("After a logged dose", rhr(comparison.loggedMean, comparison.loggedNights))
                        GooseKeyValueRow("After other days", rhr(comparison.otherMean, comparison.otherNights))
                        if (comparison.coLoggedNights > 0) {
                            Text("Other compounds were logged on ${comparison.coLoggedNights} of ${comparison.loggedNights} dose days.", style = GooseType.Caption)
                        }
                        if (!enough) Text("Averages need 5 measured nights in each group.", style = GooseType.Caption)
                        Spacer(Modifier.height(GooseSpacing.S12))
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceInstrument).navigationBarsPadding()) {
        headerSlot()
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            namedWeekChromeSlot(levels.orEmpty(), history, { history = it }, onRetry)
            if (!history && week != null) {
                val index = selected.dayOfWeek.value - 1
                val day = week.days[index]
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                    if (levels == null) GooseRecordRow(title = "Estimated levels unavailable", trailingText = "Retry", onClick = onRetry)
                    if (day.doses.isNotEmpty()) {
                        GooseSectionLabel("Entries · ${day.doses.size}")
                        val ordered = day.doses.sortedBy { it.takenAtEpochSec }
                        for (dose in WeekEntryPage(ordered, ordered.firstOrNull()?.takenAtEpochSec, "Entries")) {
                            GooseRecordRow(
                                title = formatConsumerDoseTitle(dose),
                                timeText = dates.time(dose.takenAtEpochSec, range.zone),
                                leadingDotColor = GooseCompoundColors.forCompound(dose.compoundId),
                                onClick = { onDose(dose.id, selected.toEpochDay()) },
                            )
                        }
                        val nextRhr = if (index == 6) week.followingNightRhr else week.days[index + 1].nightRhr
                        GooseKeyValueRow(
                            key = "Night ending ${dates.weekdayDayMonth(selected.plusDays(1))}",
                            value = nextRhr?.let { "$it bpm · 1 night" } ?: "—",
                        )
                        GooseRecordRow("Nights after logged days", subtitle = "Prior 8 weeks", onClick = { showNights = true })
                    }
                    GooseRecordRow(title = "Open day", subtitle = dates.weekdayDayMonth(selected), onClick = { onDay(selected.toEpochDay()) })
                }
            }
        }
    }
}
