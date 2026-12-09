package com.noop.ui.sleep

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.CircadianEngine
import com.noop.analytics.SleepRegularity
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreSleepDebt
import com.noop.core.runCatchingCancellable
import com.noop.ui.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import androidx.compose.ui.graphics.Color
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import java.time.LocalTime
import com.noop.ui.designsystem.rememberGooseDateFormats

@Composable
internal fun GooseSleepCircadianHost(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    regularity: SleepRegularity?,
    sleepDebt: CoreSleepDebt.Ledger?,
    onOpenSleepPlanner: () -> Unit,
    onOpenSriMetric: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var model by remember(selectedDate) {
        mutableStateOf<GooseSleepCircadianMath.SleepCircadianCorridorModel?>(null)
    }

    LaunchedEffect(selectedDate, coreRevision, regularity, sleepDebt) {
        model = loadSleepCircadianCorridor(
            context = context,
            viewModel = viewModel,
            selectedDate = selectedDate,
            regularity = regularity,
            sleepDebt = sleepDebt,
        )
    }

    val resolved = model ?: remember(selectedDate, regularity, sleepDebt) {
        GooseSleepCircadianMath.evaluate(
            selectedDate = selectedDate,
            nights = emptyList(),
            regularity = regularity,
            sleepDebt = sleepDebt,
        )
    }

    SleepCircadianTiming(
        model = resolved,
        onOpenSleepPlanner = onOpenSleepPlanner,
        onOpenSriMetric = onOpenSriMetric,
        modifier = modifier,
    )
}

private suspend fun loadSleepCircadianCorridor(
    context: android.content.Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    regularity: SleepRegularity?,
    sleepDebt: CoreSleepDebt.Ledger?,
): GooseSleepCircadianMath.SleepCircadianCorridorModel = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val zone = ZoneId.systemDefault()
    val nightsFromSec = selectedDate.minusDays(14).atStartOfDay(zone).toEpochSecond()
    val nightsToSec = selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond()
    val coreNights = runCatchingCancellable {
        CoreRead.nights(nightsFromSec, nightsToSec)
    }.getOrNull().orEmpty()

    val hrBuckets = runCatchingCancellable {
        viewModel.repo.hrBucketsUnion(
            activeDeviceId = viewModel.activeStrapId,
            from = nightsFromSec,
            to = nightsToSec,
            bucketSeconds = 3600L,
        )
    }.getOrNull().orEmpty()

    val sumsByHour = DoubleArray(24)
    val countsByHour = IntArray(24)
    val observedDays = HashSet<LocalDate>()
    for (b in hrBuckets) {
        if (!b.avgBpm.isFinite() || b.avgBpm <= 25.0) continue
        val zdt = Instant.ofEpochSecond(b.bucket).atZone(zone)
        observedDays.add(zdt.toLocalDate())
        val h = zdt.hour.coerceIn(0, 23)
        sumsByHour[h] += b.avgBpm
        countsByHour[h] += 1
    }
    val activityBins = buildList {
        for (h in 0 until 24) {
            if (countsByHour[h] > 0) {
                add(CircadianEngine.ActivityBin(h + 0.5, sumsByHour[h] / countsByHour[h]))
            }
        }
    }

    GooseSleepCircadianMath.fromCoreNights(
        selectedDate = selectedDate,
        nights = coreNights,
        zone = zone,
        regularity = regularity,
        sleepDebt = sleepDebt,
        hrBins = activityBins,
        hrDaysObserved = observedDays.size,
    )
}

/**
 * The night's timing against the last seven: regularity, each night's sleep window on one evening-to-morning scale
 * with the usual midpoint band behind it, and tonight's target bedtime, which opens the planner.
 */
@Composable
internal fun SleepCircadianTiming(
    model: GooseSleepCircadianMath.SleepCircadianCorridorModel,
    onOpenSleepPlanner: () -> Unit,
    onOpenSriMetric: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val isToday = remember(model.selectedDate) { model.selectedDate == com.noop.ui.logicalDayNow() }
    Column(modifier.fillMaxWidth()) {
        GooseSection(title = GooseGlossary.SLEEP_CONSISTENCY, trailingDoor = model.sriPillText, onTrailingClick = onOpenSriMetric) {
            Text(model.headlineText, style = GooseType.Body.copy(color = tokens.contentPrimary))
            model.streakBadgeText?.let { Text(it, style = GooseType.Caption.copy(color = tokens.signalRecoveryHigh)) }
            model.phaseAlignmentText?.let {
                Text(it, style = GooseType.Caption.copy(color = if (model.phaseAligned) tokens.contentSecondary else tokens.signalWarning))
            }
        }
        GooseSection(
            title = "Last 7 nights",
            trailingDoor = "Usual midpoint ${model.targetMidpointText}",
            modifier = Modifier.semantics { contentDescription = "7-night sleep timing around a ${model.targetMidpointText} midpoint" },
        ) {
            model.nights.forEach { night ->
                GooseKeyValueRow(key = night.dayLabel, value = if (night.hasSleep) "${night.bedtimeText} – ${night.wakeText}" else "—", showRule = false)
                // The sleep window sits on the 8 pm to 10 am scale; the band is the usual midpoint, the dot this night's.
                GooseProportionTrack(
                    shares = if (night.hasSleep) listOf(
                        GooseProportionShare(night.startFraction, Color.Transparent),
                        GooseProportionShare(night.endFraction - night.startFraction, tokens.signalSleep),
                    ) else emptyList(),
                    band = model.targetBandStartFraction..model.targetBandEndFraction,
                    marker = night.midFraction.takeIf { night.hasSleep },
                    markerColor = when {
                        night.withinTargetBand -> tokens.signalRecoveryHigh
                        night.shiftedWarning -> tokens.signalWarning
                        else -> tokens.contentPrimary
                    },
                )
            }
            Row(Modifier.fillMaxWidth()) {
                val start = GooseSleepCircadianMath.CORRIDOR_START_CLOCK_MIN
                val end = (start + GooseSleepCircadianMath.CORRIDOR_SPAN_MINUTES) % 1440
                Text(dates.time(LocalTime.of(start / 60, start % 60)), Modifier.weight(1f), style = GooseType.Caption)
                Text(dates.time(LocalTime.of(end / 60, end % 60)), style = GooseType.Caption)
            }
        }
        Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
            GooseRecordRow(
                title = if (isToday) "Tonight's target bedtime" else "Target bedtime",
                subtitle = model.targetBedtimeReasonText,
                subtitleMaxLines = 2,
                trailingText = model.targetBedtimeWindowText,
                onClick = onOpenSleepPlanner,
            )
        }
    }
}
