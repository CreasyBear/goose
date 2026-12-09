package com.noop.ui.today

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.core.CoreRead
import com.noop.core.SleepActions
import com.noop.data.WorkoutRow
import com.noop.prefs.UnitPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.GooseDayProvenance
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseOdometer
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseHighContrast
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.chartRoleColor
import com.noop.ui.designsystem.field.ApertureDial
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.SpectralField
import com.noop.ui.designsystem.performGooseClockTick
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.device.LocalBiometricHistoryProvenance
import com.noop.ui.device.readLocalBiometricHistoryProvenance
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.nutrition.FoodEnergySummaryLine
import com.noop.ui.nutrition.GooseFoodEnergyModels
import com.noop.ui.GooseLogic
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.RecoveryTier
import com.noop.ui.RecoveryUiState
import com.noop.ui.StrainTargetBand
import com.noop.ui.UnscoredRecoveryReason
import com.noop.ui.sleep.NightActions
import com.noop.ui.sleep.SleepControl
import com.noop.ui.sleep.controls
import com.noop.ui.twin.TodayHeroTwinHost
import com.noop.ui.twin.compactDialThroatLabel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class TodayStreamInput(
    val snapshot: GooseTodaySnapshot?,
    val enabled: Boolean,
    val ghostEpochSec: Long,
    val nowEpochSec: Long,
)

@Composable
internal fun rememberVitalCells(
    day: CoreRead.Day?,
    baselines: Map<CoreRead.Metric, Double>,
    snapshotReady: Boolean,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
): List<GooseStatCell> = remember(day, baselines, snapshotReady, onOpenMetric) {
    listOf(
        GooseStatCell(
            label = GooseGlossary.HRV_SHORT,
            value = GooseLogic.formatHrvMs(day?.hrv),
            sub = GooseLogic.formatSignedDelta(day?.hrv, baselines[CoreRead.Metric.Hrv], 0, "ms"),
            onClick = { if (snapshotReady) onOpenMetric(GooseMetricKey.Hrv, GooseChartRange.D30) },
        ),
        GooseStatCell(
            label = GooseGlossary.RESTING_HR_SHORT,
            value = GooseLogic.formatBpm(day?.restingHr),
            sub = GooseLogic.formatSignedDelta(day?.restingHr?.toDouble(), baselines[CoreRead.Metric.RestingHr], 0, "bpm"),
            onClick = { if (snapshotReady) onOpenMetric(GooseMetricKey.RestingHr, GooseChartRange.D30) },
        ),
        GooseStatCell(
            label = GooseGlossary.RESPIRATORY_RATE_SHORT,
            value = GooseLogic.formatRespRate(day?.respRate),
            sub = GooseLogic.formatSignedDelta(day?.respRate, baselines[CoreRead.Metric.RespRate], 1, GooseGlossary.BREATHS_PER_MIN_UNIT),
            onClick = { if (snapshotReady) onOpenMetric(GooseMetricKey.RespRate, GooseChartRange.D30) },
        ),
    )
}

@Composable
internal fun rememberFoodEnergyLine(
    matchedSnapshot: GooseTodaySnapshot?,
    selectedDate: LocalDate,
    zone: ZoneId,
    isToday: Boolean,
    currentHour: Int,
): FoodEnergySummaryLine {
    val dates = rememberGooseDateFormats()
    return remember(matchedSnapshot, selectedDate, zone, isToday, currentHour, dates) {
        val latestMealSec = matchedSnapshot?.nutritionSummary?.latestMealEpochSec
        val bedSec = matchedSnapshot?.bedtimeEpochSec
        val latestMealLabel = latestMealSec?.let { dates.time(it, zone) }
        val hoursPreBed = latestMealSec?.let {
            bedSec?.let { bed -> ((bed - it).toDouble() / 3600.0).takeIf { h -> h.isFinite() && h >= 0.0 } }
        }
        GooseFoodEnergyModels.formatFoodEnergySummaryLine(
            summary = matchedSnapshot?.nutritionSummary,
            targetKcal = null,
            mgBurnKcal = null,
            latestMealTimeLabel = latestMealLabel,
            hoursPreBed = hoursPreBed,
            isEvening = isToday && currentHour >= 19,
        )
    }
}

internal fun formatTodaySleepSufficiencyPct(
    asleepMin: Double?,
    restPct: Double?,
    ledgerNeedMin: Double?,
): String? {
    val need = GooseGlossary.resolveSleepNeedMinutes(asleepMin, restPct, ledgerNeedMin)
    return if (asleepMin != null && need != null) {
        GooseGlossary.formatSleepSufficiencyShort(asleepMin.roundToInt(), need.roundToInt())
    } else {
        GooseLogic.formatPercent(restPct).takeIf { it != "—" }
    }
}

internal fun formatTodaySleepTrailing(
    asleepMin: Double?,
    restPct: Double?,
    ledgerNeedMin: Double?,
): String = listOfNotNull(
    formatTodaySleepSufficiencyPct(asleepMin, restPct, ledgerNeedMin),
    asleepMin?.let { GooseLogic.formatDurationMinutes(it) },
).joinToString(" · ").ifEmpty { "—" }

@Composable
internal fun TodayHeroContent(
    viewModel: AppViewModel,
    listState: LazyListState,
    selectedDate: LocalDate,
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreRead.Day?,
    dayWorkouts: List<WorkoutRow>,
    isToday: Boolean,
    symbioteCoachOpen: Boolean,
    hcSpo2ByDay: Map<String, Double> = emptyMap(),
    onToggleSymbioteCoach: () -> Unit,
    onCloseSymbioteCoach: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenCoach: () -> Unit,
    comparison: String?,
    processWakeGroup: NightActions?,
    side: @Composable () -> Unit,
    vitals: List<GooseStatCell>,
    anomalySlot: @Composable (RecoveryUiState) -> Unit = {},
    zone: ZoneId = remember { ZoneId.systemDefault() },
    coreRevision: Long = 0L,
    streamDueItem: PkPendingScheduleItem? = null,
    isStreamDueLogged: Boolean = false,
    canUndoStreamDue: Boolean = false,
    showStreamDuePulse: Boolean = false,
    onConfirmStreamDue: (PkPendingScheduleItem) -> Unit = {},
    onUndoStreamDue: (PkPendingScheduleItem) -> Unit = {},
    showVitals: Boolean = true,
    onFocusActiveChange: (Boolean) -> Unit = {},
) {
    val heroContext = LocalContext.current
    val tokens = GooseTheme.tokens
    val view = LocalView.current
    val highContrast = LocalGooseHighContrast.current
    val reducedMotion = LocalGooseReducedMotion.current
    val temp = remember { UnitPrefs.temperature(heroContext) }
    val recoveryState = remember(matchedSnapshot, day, temp) {
        resolveTodayHeroRecoveryState(matchedSnapshot, temp)
    }
    val provisionalScore = remember(recoveryState, day, matchedSnapshot) {
        resolveProvisionalCharge(recoveryState, day, matchedSnapshot?.chargeProvenance)
    }
    val recoveryTierLabel = when (recoveryState) {
        is RecoveryUiState.Settling -> if (provisionalScore != null) "Provisional" else recoveryState.message
        is RecoveryUiState.WarmingUp -> "Calibrating · Baseline ${recoveryState.validNights}/${recoveryState.target}"
        is RecoveryUiState.Scored -> {
            val base = when (recoveryState.tier) {
                RecoveryTier.High -> GooseGlossary.RECOVERY_PRIMED
                RecoveryTier.Medium -> GooseGlossary.RECOVERY_STEADY
                RecoveryTier.Low -> GooseGlossary.RECOVERY_LOW
                RecoveryTier.Calibrating -> "Calibrating · Baseline warming up"
            }
            val tierWord = GooseGlossary.recoveryTierWord(recoveryState.score.roundToInt()) ?: base
            val resolved = if (recoveryState.tier == RecoveryTier.Calibrating) base else tierWord
            recoveryState.confidenceSuffix?.let { "$resolved $it" } ?: resolved
        }
        is RecoveryUiState.Unscored -> when (recoveryState.reason) {
            UnscoredRecoveryReason.MISSING_SLEEP -> "No overnight sleep"
            UnscoredRecoveryReason.LOW_COVERAGE -> "Low overnight coverage"
            UnscoredRecoveryReason.OFF_WRIST -> "Strap off wrist"
            UnscoredRecoveryReason.HRV_MISSING -> "HRV unavailable"
            UnscoredRecoveryReason.HRV_REFUSED_OVERCOUNT -> "HRV refused · over-count"
            UnscoredRecoveryReason.RHR_MISSING -> "Resting HR unavailable"
            UnscoredRecoveryReason.INVALID_INPUT -> "Input out of range"
            UnscoredRecoveryReason.REFUSED_OTHER -> "${GooseGlossary.RECOVERY} unavailable"
        }
        RecoveryUiState.Loading -> "Loading"
    }

    val dialScore = (recoveryState as? RecoveryUiState.Scored)?.score ?: provisionalScore
    val compactTier = compactDialThroatLabel(recoveryState)

    val windowStartEpochSec = remember(selectedDate, zone) {
        TodayTimeStreamEngine.dayStreamWindowStartEpochSec(selectedDate, zone)
    }
    val nowEpochSec = remember(selectedDate, coreRevision) { Instant.now().epochSecond }
    var whatIfEnabled by remember(selectedDate) { mutableStateOf(false) }
    var ghostEpochSec by remember(selectedDate, windowStartEpochSec) {
        mutableLongStateOf(TodayTimeStreamEngine.defaultGhostDoseEpochSec(windowStartEpochSec))
    }
    val fieldFocusState = remember(selectedDate) { mutableStateOf(FieldFocusState()) }
    val fieldFocus = fieldFocusState.value

    var lastSnappedMilestoneId by remember(selectedDate) { mutableStateOf<String?>(null) }
    LaunchedEffect(fieldFocus.snappedMilestone?.id) {
        val id = fieldFocus.snappedMilestone?.id
        if (id != null && id != lastSnappedMilestoneId) {
            view.performGooseClockTick()
        }
        lastSnappedMilestoneId = id
    }
    LaunchedEffect(fieldFocus.active) {
        onFocusActiveChange(fieldFocus.active)
    }

    val peripheralAlpha by animateFloatAsState(
        targetValue = if (fieldFocus.active) GooseMotion.peripheralAlpha(highContrast) else 1f,
        animationSpec = GooseMotion.specOrSnap(
            reducedMotion,
            if (fieldFocus.active) GooseMotion.attenuate else GooseMotion.restore,
        ),
        label = "today_peripheral_foveation",
    )

    val fallbackProjection = remember(windowStartEpochSec, nowEpochSec, isToday, tokens) {
        TodayTimeStreamEngine.computeProjection(
            windowStartEpochSec = windowStartEpochSec,
            nowEpochSec = nowEpochSec,
            plannedBedtimeEpochSec = null,
            activeDoses = emptyList(),
            historyDoses = emptyList(),
            mealEpochsSec = emptyList(),
            ghostConfig = WhatIfGhostConfig(
                enabled = false,
                ghostEpochSec = TodayTimeStreamEngine.defaultGhostDoseEpochSec(windowStartEpochSec),
            ),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = tokens,
        )
    }
    val dates = rememberGooseDateFormats()
    val strapChrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val latestSnapshot by rememberUpdatedState(matchedSnapshot)
    val latestNowEpochSec by rememberUpdatedState(nowEpochSec)
    var localProvenance by remember(heroContext) { mutableStateOf(LocalBiometricHistoryProvenance()) }
    LaunchedEffect(strapChrome.syncAtForStatus, coreRevision, recentDays, zone) {
        val syncAt = strapChrome.syncAtForStatus?.takeIf { it > 0L }
        localProvenance = if (syncAt != null) {
            LocalBiometricHistoryProvenance()
        } else {
            readLocalBiometricHistoryProvenance(heroContext, viewModel, recentDays, zone)
        }
    }
    val isNoWearEstablished = remember(matchedSnapshot, day, dayWorkouts.size, localProvenance) {
        matchedSnapshot != null &&
            isTodayNoStrapData(day, dayWorkouts.size) &&
            (matchedSnapshot.baselines.isNotEmpty() || matchedSnapshot.yesterdayCharge != null || localProvenance.hasLocalHistory)
    }
    val showNoWearDay = isNoWearEstablished && (strapChrome.syncAtForStatus?.takeIf { it > 0L } == null || !isToday)
    val provenanceLabel = remember(
        strapChrome.syncAtForStatus,
        matchedSnapshot?.provenance,
        localProvenance,
        showNoWearDay,
        day?.day,
        isToday,
        selectedDate,
        nowEpochSec,
        dates,
        zone,
    ) {
        if (showNoWearDay) {
            "No strap data for this day"
        } else {
            val syncAt = strapChrome.syncAtForStatus?.takeIf { it > 0L }
            val isDayImported = matchedSnapshot?.provenance == GooseDayProvenance.WhoopCsvImport
            val effectiveSyncAt = if (isDayImported && !isToday) null else syncAt
            val isImported = isDayImported || (effectiveSyncAt == null && localProvenance.isImported)
            val fallbackTime = when {
                isImported && !isToday && day != null -> dates.dayMonth(selectedDate)
                effectiveSyncAt == null -> localProvenance.formatFallbackTimeLabel(dates, zone)
                else -> null
            }
            val baseStatus = GooseSourceLabel.formatSyncOrImportStatus(
                lastSyncEpochSec = effectiveSyncAt,
                nowEpochSec = nowEpochSec,
                isImported = isImported,
                fallbackTimeLabel = fallbackTime,
                batteryPct = null,
            )
            if (effectiveSyncAt != null && !isImported) {
                "$baseStatus · ${dates.time(effectiveSyncAt, zone)}"
            } else {
                baseStatus
            }
        }
    }
    var computedProjection by remember(selectedDate, windowStartEpochSec, tokens) {
        mutableStateOf<TodayTimeStreamProjection?>(null)
    }
    LaunchedEffect(windowStartEpochSec, tokens) {
        snapshotFlow {
            TodayStreamInput(
                snapshot = latestSnapshot,
                enabled = whatIfEnabled,
                ghostEpochSec = ghostEpochSec,
                nowEpochSec = latestNowEpochSec,
            )
        }
            .conflate()
            .collect { input ->
                val snap = input.snapshot
                val dayProfile = snap?.dayProfile
                val pkSnap = dayProfile?.pk24hSnap
                val next = withContext(Dispatchers.Default) {
                    val hrNorm = TodayTimeStreamEngine.buildMeasuredHrNormalized(
                        hrSamples = dayProfile?.hrSamples.orEmpty(),
                        windowStartEpochSec = windowStartEpochSec,
                    )
                    val nadirStart = pkSnap?.nocturnalNadir?.sleepStartEpochSec
                    val nadirOffset = pkSnap?.nocturnalNadir?.rhrNadirOffsetHours
                    val nadirEpoch = if (nadirStart != null && nadirOffset != null) {
                        nadirStart + (nadirOffset * 3_600.0).toLong()
                    } else {
                        null
                    }
                    TodayTimeStreamEngine.computeProjection(
                        windowStartEpochSec = windowStartEpochSec,
                        nowEpochSec = input.nowEpochSec,
                        plannedBedtimeEpochSec = snap?.bedtimeEpochSec ?: pkSnap?.plannedBedtimeEpochSec,
                        activeDoses = snap?.dayPkDoses.orEmpty(),
                        historyDoses = snap?.historyPkDoses.orEmpty(),
                        mealEpochsSec = snap?.dayMealEpochsSec.orEmpty(),
                        ghostConfig = WhatIfGhostConfig(
                            enabled = input.enabled,
                            ghostEpochSec = input.ghostEpochSec,
                        ),
                        measuredHr = hrNorm,
                        mainNight = dayProfile?.mainNight,
                        nadirEpochSec = nadirEpoch,
                        nadirBpm = null,
                        tokens = tokens,
                    )
                }
                computedProjection = next
            }
    }
    val activeProjection = computedProjection ?: fallbackProjection
    val nowFraction = remember(isToday, nowEpochSec, windowStartEpochSec) {
        // Past midnight but before the 04:00 logical-day turn, now is outside the window: no NOW rule pinned at 12 AM.
        if (isToday) TodayTimeStreamEngine.windowFractionOrHidden(nowEpochSec, windowStartEpochSec) else -1f
    }
    val bedtimeFraction = remember(activeProjection.bedtimeEpochSec, windowStartEpochSec) {
        // A bed-by strictly after midnight has no place on today's axis; exactly 12:00 AM sits on its right edge.
        TodayTimeStreamEngine.windowFractionOrHidden(activeProjection.bedtimeEpochSec, windowStartEpochSec)
    }
    val explicitRecoveryTierText = compactTier.takeIf { it.isNotBlank() }?.let {
        "${GooseGlossary.RECOVERY} · $it"
    } ?: GooseGlossary.RECOVERY
    val odometerDisplay = remember(
        fieldFocus,
        activeProjection.series,
        matchedSnapshot?.dayProfile?.hrSamples,
        dialScore,
        explicitRecoveryTierText,
        comparison,
        zone,
        dates,
    ) {
        TodayTimeStreamEngine.resolveHeroOdometerDisplay(
            focus = fieldFocus,
            series = activeProjection.series,
            hrSamples = matchedSnapshot?.dayProfile?.hrSamples.orEmpty(),
            restingNumeralText = GooseLogic.formatPercent(dialScore),
            restingTierText = explicitRecoveryTierText,
            restingDetailText = comparison,
            zone = zone,
            dates = dates,
        )
    }

    val dialRecoveryColor: Color? = if (dialScore != null && !showNoWearDay) tokens.signalNeutralSilver else null
    val dialDoseColor = GooseCompoundColors.forCompound(PkCompoundCatalog.CAFFEINE.id, tokens)

    Column(modifier = Modifier.fillMaxWidth()) {
        TodayWhisperClockLine(
            selectedDate = selectedDate,
            isToday = isToday,
            nowEpochSec = nowEpochSec,
            zone = zone,
            peripheralAlpha = peripheralAlpha,
            provenanceLabel = provenanceLabel,
            emphasizeProvenance = showNoWearDay,
        )
        TodayHeroTwinHost(
            viewModel = viewModel,
            listState = listState,
            selectedDate = selectedDate,
            matchedSnapshot = matchedSnapshot,
            day = day,
            recoveryState = recoveryState,
            recoveryTierLabel = recoveryTierLabel,
            provisionalScore = provisionalScore,
            dayWorkouts = dayWorkouts,
            isToday = isToday,
            symbioteCoachOpen = symbioteCoachOpen,
            onToggleSymbioteCoach = onToggleSymbioteCoach,
            onCloseSymbioteCoach = onCloseSymbioteCoach,
            onOpenRecovery = onOpenRecovery,
            onOpenCoach = onOpenCoach,
            fieldSeries = activeProjection.series,
            fieldFocus = fieldFocus,
            bedtimeCaffeineOverrideMg = if (whatIfEnabled) activeProjection.projectedBedtimeCaffeineMg else null,
            dialHost = { dial, quip, externalHeadline ->
                TodayMajor(
                    dial = {
                        if (externalHeadline) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                ApertureDial(
                                    series = activeProjection.series,
                                    focus = fieldFocusState,
                                    nowFraction = nowFraction,
                                    bedtimeFraction = bedtimeFraction,
                                    modifier = Modifier.size(GooseSpacing.ApertureDialSize),
                                    onFocusChange = { fieldFocusState.value = it },
                                    onGhostDrag = { frac ->
                                        whatIfEnabled = true
                                        ghostEpochSec = TodayTimeStreamEngine.fractionToGhostDoseEpochSec(
                                            xFraction = frac,
                                            windowStartEpochSec = windowStartEpochSec,
                                        )
                                    },
                                ) {
                                    dial()
                                }
                                Spacer(Modifier.height(GooseSpacing.S4))
                                TodayDialKey(
                                    recoveryColor = dialRecoveryColor,
                                    sleepColor = tokens.signalSleep,
                                    doseColor = dialDoseColor,
                                )
                            }
                        } else {
                            dial()
                        }
                    },
                    caption = {
                        TodayChargeCaption(
                            quip = quip,
                            provisional = provisionalScore != null && !odometerDisplay.isFocused,
                            comparison = odometerDisplay.detailText,
                            processWakeGroup = processWakeGroup,
                            onOpenRecovery = onOpenRecovery,
                            headlineValue = if (externalHeadline) odometerDisplay.numeralText else null,
                            tierText = if (externalHeadline) odometerDisplay.tierText else null,
                        )
                    },
                    side = {
                        Box(Modifier.alpha(peripheralAlpha)) {
                            side()
                        }
                    },
                )
            },
        )

        Spacer(Modifier.height(GooseSpacing.S4))
        SpectralField(
            series = activeProjection.series,
            focus = fieldFocusState,
            nowFraction = nowFraction,
            bedtimeFraction = bedtimeFraction,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = GooseSpacing.PageEdge)
                .height(GooseSpacing.SpectralFieldHeight),
            onFocusChange = { fieldFocusState.value = it },
        )
        Spacer(Modifier.height(GooseSpacing.S4))
        TodayWhatIfSimulator(
            enabled = whatIfEnabled,
            ghostEpochSec = ghostEpochSec,
            windowStartEpochSec = windowStartEpochSec,
            bedtimeEpochSec = activeProjection.bedtimeEpochSec,
            projectedBedtimeCaffeineMg = activeProjection.projectedBedtimeCaffeineMg,
            taggedLatencyNightsCount = matchedSnapshot?.taggedLatencyNightsCount ?: 0,
            zone = zone,
            peripheralAlpha = peripheralAlpha,
            onToggleEnabled = { whatIfEnabled = !whatIfEnabled },
            onGhostEpochChange = { newEpoch ->
                whatIfEnabled = true
                ghostEpochSec = newEpoch
            },
        )
        if (streamDueItem != null) {
            Spacer(Modifier.height(GooseSpacing.S4))
            TodayStreamDueCheckin(
                item = streamDueItem,
                isLogged = isStreamDueLogged,
                canUndo = canUndoStreamDue,
                showOpticalPulse = showStreamDuePulse,
                zone = zone,
                peripheralAlpha = peripheralAlpha,
                onLogClick = { onConfirmStreamDue(streamDueItem) },
                onUndoClick = { onUndoStreamDue(streamDueItem) },
                nowEpochSec = nowEpochSec,
            )
        }

        if (showVitals) {
            Spacer(Modifier.height(GooseSpacing.S4))
            TodayVitalsSummary(
                vitals = vitals,
                recoveryState = recoveryState,
                focusActive = fieldFocus.active,
                anomalySlot = anomalySlot,
            )
        }
    }
}

@Composable
internal fun TodayVitalsSummary(
    vitals: List<GooseStatCell>,
    recoveryState: RecoveryUiState,
    focusActive: Boolean,
    anomalySlot: @Composable (RecoveryUiState) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val highContrast = LocalGooseHighContrast.current
    val reducedMotion = LocalGooseReducedMotion.current
    val peripheralAlpha by animateFloatAsState(
        targetValue = if (focusActive) GooseMotion.peripheralAlpha(highContrast) else 1f,
        animationSpec = GooseMotion.specOrSnap(
            reducedMotion,
            if (focusActive) GooseMotion.attenuate else GooseMotion.restore,
        ),
        label = "today_vitals_foveation",
    )
    Column(Modifier.fillMaxWidth()) {
        GooseStatStrip(
            cells = vitals,
            modifier = Modifier.alpha(peripheralAlpha),
        )
        Text(
            "Change vs prior 7d",
            style = GooseType.Caption.copy(color = tokens.contentTertiary),
            modifier = Modifier
                .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4)
                .alpha(peripheralAlpha),
        )
        anomalySlot(recoveryState)
    }
}

/** Sleep and Day strain on clean hairline rows + proportion tracks (zero nested card box). */
@Composable
internal fun TodayInstrumentSide(
    matchedSnapshot: GooseTodaySnapshot?,
    day: CoreRead.Day?,
    targetBand: StrainTargetBand,
    meterDeltas: TodayQuietMeterDeltas,
    onOpenSleep: () -> Unit,
    onOpenStrain: () -> Unit,
    dayWorkoutsCount: Int = 0,
    sleepDoor: String = "Last night",
    onOpenSleepDoor: () -> Unit = onOpenSleep,
) {
    val tokens = GooseTheme.tokens
    val effectiveEffort = if (isTodayNoStrapData(day, dayWorkoutsCount)) null else day?.effort
    val noteStyle = GooseType.Caption.copy(color = tokens.contentTertiary)
    val sleepVs7d = GooseGlossary.formatVsSevenDay(meterDeltas.sleepDelta7d)
    val sleepNote = listOfNotNull(meterDeltas.sleepBaselineLabel, sleepVs7d)
        .joinToString(" · ").ifEmpty { null }
    val sleepPctText = formatTodaySleepSufficiencyPct(
        asleepMin = day?.sleepMinutes,
        restPct = day?.rest,
        ledgerNeedMin = matchedSnapshot?.sleepNeedMinutes,
    )
    val sleepTrailing = formatTodaySleepTrailing(
        asleepMin = day?.sleepMinutes,
        restPct = day?.rest,
        ledgerNeedMin = matchedSnapshot?.sleepNeedMinutes,
    )
    val sleepFrac = sleepPctText?.removeSuffix("%")?.toFloatOrNull()?.let { (it / 100f).coerceIn(0f, 1f) }
        ?: day?.rest?.let { (it / 100.0).toFloat().coerceIn(0f, 1f) } ?: 0f

    val strainTargetText = if (matchedSnapshot != null) {
        "Target ${GooseLogic.formatStrain(targetBand.min)}–${GooseLogic.formatStrain(targetBand.max)}"
    } else null
    val strainVs7d = GooseGlossary.formatVsSevenDay(meterDeltas.strainDelta7d)
    val strainNote = listOfNotNull(meterDeltas.strainBaselineLabel, strainVs7d)
        .joinToString(" · ").ifEmpty { null }
    val strainFrac = effectiveEffort?.let { (it / 100.0).toFloat().coerceIn(0f, 1f) } ?: 0f
    val strainBand = if (matchedSnapshot != null) {
        (targetBand.min.toFloat() / 21f)..(targetBand.max.toFloat() / 21f)
    } else null

    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
        GooseHairlineDivider()
        Spacer(Modifier.height(GooseSpacing.S8))
        // §7.1: the row opens the night; its trailing door is `Last night ›`, or `Bed by 21:10 ›` to the planner.
        GooseRecordRow(
            title = GooseGlossary.SLEEP,
            subtitle = sleepTrailing,
            trailingText = sleepDoor,
            onClick = onOpenSleep,
            onTrailingClick = onOpenSleepDoor,
            belowContent = {
                GooseProportionTrack(shares = listOf(GooseProportionShare(sleepFrac, tokens.signalSleep)))
            },
        )
        if (sleepNote != null) Text(sleepNote, style = noteStyle)
        Spacer(Modifier.height(GooseSpacing.S8))
        GooseHairlineDivider()
        Spacer(Modifier.height(GooseSpacing.S8))
        GooseRecordRow(
            title = "Day strain",
            trailingText = "${GooseLogic.formatStrainFromEffort(effectiveEffort)} of 21",
            onClick = onOpenStrain,
            belowContent = {
                GooseProportionTrack(
                    shares = listOf(GooseProportionShare(strainFrac, tokens.signalStrain)),
                    band = strainBand,
                )
            },
        )
        if (strainTargetText != null) Text(strainTargetText, style = noteStyle)
        if (strainNote != null) Text(strainNote, style = noteStyle)
        Spacer(Modifier.height(GooseSpacing.S8))
        GooseHairlineDivider()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TodayDialKey(
    recoveryColor: Color?,
    sleepColor: Color,
    doseColor: Color,
) {
    FlowRow(
        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        if (recoveryColor != null) {
            TodayDialKeyItem(color = recoveryColor, label = GooseGlossary.RECOVERY)
        }
        TodayDialKeyItem(color = sleepColor, label = GooseGlossary.SLEEP)
        TodayDialKeyItem(color = doseColor, label = GooseGlossary.DOSES)
    }
}

@Composable
private fun TodayDialKeyItem(color: Color, label: String) {
    val tokens = GooseTheme.tokens
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        Box(Modifier.size(GooseSpacing.S8).background(color, GooseShapes.Subtle))
        Text(
            text = label,
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
    }
}

@Composable
internal fun TodayMajor(
    dial: @Composable () -> Unit,
    caption: @Composable () -> Unit,
    side: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth().testTag("today-major")) {
        Spacer(Modifier.height(GooseSpacing.S8))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { dial() }
        Spacer(Modifier.height(GooseSpacing.S8))
        caption()
        Spacer(Modifier.height(GooseSpacing.S8))
        side()
    }
}

@Composable
internal fun TodayChargeCaption(
    quip: String?,
    provisional: Boolean,
    comparison: String?,
    processWakeGroup: NightActions?,
    onOpenRecovery: () -> Unit,
    headlineValue: String? = null,
    tierText: String? = null,
    actions: SleepActions = SleepActions.shared,
) {
    val tokens = GooseTheme.tokens
    val wakeTarget = processWakeGroup?.wakeTarget
    val canProcess = remember(processWakeGroup, actions) {
        processWakeGroup != null && wakeTarget != null && actions.readerIntegrated &&
            SleepControl.Process in actions.controls(processWakeGroup, wakeSlot = true, settling = true)
    }
    var failed by rememberSaveable(wakeTarget?.id) { mutableStateOf(false) }
    var attempted by rememberSaveable(wakeTarget?.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val process: () -> Unit = {
        if (wakeTarget != null) scope.launch { failed = actions.confirm(wakeTarget) is SleepActions.Result.Failure }
    }
    LaunchedEffect(wakeTarget?.id, canProcess) {
        if (canProcess && !attempted) {
            attempted = true
            process()
        }
    }
    val lines = if (quip != null) listOf(quip) else listOfNotNull(
        if (provisional) (if (failed) "Provisional" else "Provisional · processing sleep") else null,
        comparison,
    )
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = GooseSpacing.TouchTarget)
                .clickable(role = Role.Button, onClick = onOpenRecovery),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f, fill = false),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (headlineValue != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GooseOdometer(
                            text = headlineValue,
                            style = GooseType.Monument,
                            color = tokens.contentPrimary,
                            liveRegionPolite = true,
                            modifier = Modifier.testTag("today-charge-numeral"),
                        )
                        if (!tierText.isNullOrBlank()) {
                            Text(
                                text = tierText,
                                style = GooseType.Caption.copy(color = tokens.contentPrimary),
                                maxLines = 2,
                                modifier = Modifier.testTag("today-charge-tier"),
                            )
                        }
                    }
                }
                lines.forEach {
                    Text(it, style = GooseType.Caption.copy(color = tokens.contentSecondary), textAlign = TextAlign.Center)
                }
            }
            Text(" ›", style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        if (canProcess && failed) GooseTextDoor(text = "Process sleep again ›", onClick = process)
    }
}
