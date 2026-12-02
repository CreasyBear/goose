package com.noop.ui.goose

import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.IllnessDistance
import com.noop.analytics.IllnessSignalEngine
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.logicalDayNow
import com.noop.ui.readMergedJournal
import com.noop.ui.writeNativeJournalAnswer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal const val SICK_JOURNAL_QUESTION: String = "Did you feel sick or ill?"
internal val UNWELL_JOURNAL_WORD_REGEX: Regex =
    Regex("""\b(sick|ill|illness|fever)\b""", RegexOption.IGNORE_CASE)

internal fun isUnwellJournalQuestion(question: String): Boolean =
    UNWELL_JOURNAL_WORD_REGEX.containsMatchIn(question)

internal fun unwellToggleWriteTargets(
    nextSick: Boolean,
    matchedSickQuestions: List<String>,
): List<String> = if (nextSick) {
    listOf(SICK_JOURNAL_QUESTION)
} else {
    (listOf(SICK_JOURNAL_QUESTION) + matchedSickQuestions).distinct()
}

internal fun sickToggleLabel(taggedSick: Boolean, isToday: Boolean): String = when {
    taggedSick -> "Tagged Unwell"
    isToday -> "Tag Unwell Today"
    else -> "Tag Unwell"
}

internal fun isRestModeActiveForDate(
    window: RestWindow?,
    selectedDate: LocalDate,
    today: LocalDate,
    nowEpochMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): Boolean {
    if (window == null || selectedDate.isAfter(today)) return false
    if (selectedDate == today) return window.active(nowEpochMs)
    val activatedDate = Instant.ofEpochMilli(window.activatedAtEpochMs).atZone(zone).toLocalDate()
    if (selectedDate.isBefore(activatedDate)) return false
    val expiresMs = window.expiresAtEpochMs ?: return true
    val lastActiveDate = Instant.ofEpochMilli((expiresMs - 1L).coerceAtLeast(window.activatedAtEpochMs))
        .atZone(zone)
        .toLocalDate()
    return !selectedDate.isAfter(lastActiveDate)
}

@Immutable
internal data class TodayAnomalyBannerModel(
    val title: String,
    val detail: String?,
    val isAlertTone: Boolean,
)

internal fun resolveTodayAnomalyBanner(
    recoveryState: RecoveryUiState,
    radarModel: GooseDeviationRadarMath.DeviationRadarUiModel?,
): TodayAnomalyBannerModel? {
    val scored = recoveryState as? RecoveryUiState.Scored
    val feverFlagged = scored?.feverFlagged == true
    val illnessLevel = radarModel?.illnessResult?.level
    val restActive = radarModel?.restModeActive == true
    val multiSignal = illnessLevel == IllnessSignalEngine.Level.RAISED ||
        illnessLevel == IllnessSignalEngine.Level.ALREADY_UNWELL

    if (!feverFlagged && !multiSignal && !restActive) return null

    if (restActive && !feverFlagged && !multiSignal) {
        return TodayAnomalyBannerModel(
            title = "Rest Mode · Baselines protected · Strain target 0.0-6.0",
            detail = "28-day HRV and RHR baselines quarantined while resting",
            isAlertTone = false,
        )
    }

    if (feverFlagged && scored != null) {
        val baseTitle = scored.feverBannerTitle ?: "Elevated skin temp"
        val shifted = radarModel?.shiftedCount ?: 0
        val measured = radarModel?.measuredCount ?: 0
        val title = if (shifted >= 2 && measured >= 2) {
            "$baseTitle · $shifted of $measured vitals shifted"
        } else {
            baseTitle
        }
        val detail = if (restActive) {
            "Rest Mode active · ${scored.feverBannerDetail ?: "Baselines protected"}"
        } else {
            scored.feverBannerDetail
        }
        return TodayAnomalyBannerModel(
            title = title,
            detail = detail,
            isAlertTone = shifted >= 2,
        )
    }

    val headline = radarModel?.statusHeadline ?: "Multiple overnight vitals shifted"
    val detail = if (restActive) {
        "Rest Mode · Baselines protected · Strain target 0.0-6.0"
    } else {
        radarModel?.illnessResult?.firedSignals
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(" · ")
            ?: radarModel?.trainingPrescription
    }
    return TodayAnomalyBannerModel(
        title = headline,
        detail = detail,
        isAlertTone = illnessLevel == IllnessSignalEngine.Level.RAISED,
    )
}

@Immutable
internal data class RadarJournalFlags(
    val sick: Boolean = false,
    val alcohol: Boolean = false,
    val stress: Boolean = false,
    val sauna: Boolean = false,
    val matchedSickQuestions: List<String> = emptyList(),
)

internal fun computeRadarJournalFlags(entries: List<com.noop.data.JournalEntry>): RadarJournalFlags {
    val matchedSick = entries
        .filter { it.answeredYes && isUnwellJournalQuestion(it.question) }
        .map { it.question }
        .distinct()
    val alcohol = entries.any { it.answeredYes && it.question.contains("alcohol", ignoreCase = true) }
    val stress = entries.any { it.answeredYes && it.question.contains("stress", ignoreCase = true) }
    val sauna = entries.any { it.answeredYes && it.question.contains("sauna", ignoreCase = true) }
    return RadarJournalFlags(
        sick = matchedSick.isNotEmpty(),
        alcohol = alcohol,
        stress = stress,
        sauna = sauna,
        matchedSickQuestions = matchedSick,
    )
}

internal fun shouldLoadChildRadarJournalFlags(
    hasPreloadedFlags: Boolean,
    mutationTick: Int,
    handledMutationTick: Int = 0,
): Boolean = !hasPreloadedFlags || mutationTick > handledMutationTick

@Composable
internal fun GooseTodayAnomalySection(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    recoveryState: RecoveryUiState,
    isToday: Boolean,
    onOpenRecovery: () -> Unit,
    preloadedHcSpo2ByDay: Map<String, Double>? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val hcSpo2ByDay = preloadedHcSpo2ByDay
        ?: rememberHealthConnectSpo2ByDay(viewModel = viewModel, anchorDate = selectedDate)

    var journalFlags by remember(selectedDate) { mutableStateOf(RadarJournalFlags()) }
    LaunchedEffect(selectedDate, coreRevision) {
        journalFlags = loadRadarJournalFlags(viewModel, selectedDate)
    }

    val prefs = remember(context) { NoopPrefs.of(context) }
    val store = remember(prefs) { GooseRestMode(prefs) }
    val owner = remember(coreRevision) { CoreReaderState.readerScope.activeDeviceId }
    var restWindow by remember(store, owner) { mutableStateOf(store.read()) }
    DisposableEffect(store, owner) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == GooseRestMode.KEY) restWindow = store.read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        restWindow = store.read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val todayDate = remember(coreRevision) { logicalDayNow() }
    val restActive = isRestModeActiveForDate(
        window = restWindow,
        selectedDate = selectedDate,
        today = if (isToday) selectedDate else todayDate,
        nowEpochMs = System.currentTimeMillis(),
    )

    val scored = recoveryState as? RecoveryUiState.Scored
    val radarModel = remember(
        selectedDate,
        days,
        hcSpo2ByDay,
        restActive,
        journalFlags,
        scored?.feverFlagged,
        scored?.skinTempDevC,
        scored?.tier,
    ) {
        GooseDeviationRadarMath.evaluate(
            selectedDate = selectedDate,
            days = days,
            hcSpo2ByDay = hcSpo2ByDay,
            restModeActive = restActive,
            taggedSickToday = journalFlags.sick,
            confounderAlcohol = journalFlags.alcohol,
            confounderStress = journalFlags.stress,
            confounderSauna = journalFlags.sauna,
            feverFlagged = scored?.feverFlagged == true,
            skinTempDevOverride = scored?.skinTempDevC,
            recoveryTier = scored?.tier,
        )
    }

    val banner = remember(recoveryState, radarModel) {
        resolveTodayAnomalyBanner(recoveryState, radarModel)
    }

    if (banner != null) {
        Spacer(Modifier.height(12.dp))
        GooseHairlineDivider()
        GooseStatusStrip(
            title = banner.title,
            detail = banner.detail,
            dotColor = if (banner.isAlertTone) tokens.signalRecoveryLow else tokens.signalWarning,
            actionLabel = "DETAILS",
            onAction = onOpenRecovery,
        )
        GooseHairlineDivider()
    } else if (isToday) {
        GooseRestModeControl(toggle = false)
    }
}

@Composable
internal fun GooseDeviationRadarHost(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    feverFlagged: Boolean = false,
    skinTempDevOverride: Double? = null,
    recoveryTier: RecoveryTier? = null,
    collapsibleWhenNominal: Boolean = true,
    onOpenMetric: (GooseMetricKey) -> Unit,
    modifier: Modifier = Modifier,
    preloadedHcSpo2ByDay: Map<String, Double>? = null,
    preloadedJournalFlags: RadarJournalFlags? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val hcSpo2ByDay = preloadedHcSpo2ByDay
        ?: rememberHealthConnectSpo2ByDay(viewModel = viewModel, anchorDate = selectedDate)

    var mutationTick by remember(selectedDate) { mutableIntStateOf(0) }
    var handledMutationTick by remember(selectedDate) { mutableIntStateOf(0) }
    var journalFlags by remember(selectedDate, preloadedJournalFlags) {
        mutableStateOf(preloadedJournalFlags ?: RadarJournalFlags())
    }
    LaunchedEffect(selectedDate, coreRevision, mutationTick, preloadedJournalFlags != null) {
        if (shouldLoadChildRadarJournalFlags(preloadedJournalFlags != null, mutationTick, handledMutationTick)) {
            journalFlags = loadRadarJournalFlags(viewModel, selectedDate)
            handledMutationTick = mutationTick
        }
    }

    val prefs = remember(context) { NoopPrefs.of(context) }
    val store = remember(prefs) { GooseRestMode(prefs) }
    val owner = remember(coreRevision) { CoreReaderState.readerScope.activeDeviceId }
    var restWindow by remember(store, owner) { mutableStateOf(store.read()) }
    var savingRestMode by remember { mutableStateOf(false) }

    LaunchedEffect(store, owner) {
        withContext(Dispatchers.IO) {
            CoreRead.open(context)
            store.sync(null, adoptLegacy = true, expectedOwner = owner)
        }
        restWindow = store.read()
    }
    DisposableEffect(store, owner) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == GooseRestMode.KEY) restWindow = store.read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        restWindow = store.read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val todayDate = remember(coreRevision) { logicalDayNow() }
    val isToday = selectedDate == todayDate
    val liveRestActive by produceState(restWindow?.active(System.currentTimeMillis()) == true, restWindow) {
        val w = restWindow
        value = w?.active(System.currentTimeMillis()) == true
        if (value && w?.expiresAtEpochMs != null) {
            delay((w.expiresAtEpochMs - System.currentTimeMillis()).coerceAtLeast(0L))
            value = false
        }
    }
    val restActive = isRestModeActiveForDate(
        window = restWindow,
        selectedDate = selectedDate,
        today = todayDate,
        nowEpochMs = System.currentTimeMillis(),
    ) && (!isToday || liveRestActive)

    val radarModel = remember(
        selectedDate,
        days,
        hcSpo2ByDay,
        restActive,
        journalFlags,
        feverFlagged,
        skinTempDevOverride,
        recoveryTier,
    ) {
        GooseDeviationRadarMath.evaluate(
            selectedDate = selectedDate,
            days = days,
            hcSpo2ByDay = hcSpo2ByDay,
            restModeActive = restActive,
            taggedSickToday = journalFlags.sick,
            confounderAlcohol = journalFlags.alcohol,
            confounderStress = journalFlags.stress,
            confounderSauna = journalFlags.sauna,
            feverFlagged = feverFlagged,
            skinTempDevOverride = skinTempDevOverride,
            recoveryTier = recoveryTier,
        )
    }

    var manualExpand by remember(selectedDate, radarModel.autoExpanded) {
        mutableStateOf(radarModel.autoExpanded || !collapsibleWhenNominal)
    }
    val expanded = manualExpand || radarModel.autoExpanded || !collapsibleWhenNominal

    GooseDeviationRadarPanel(
        model = radarModel,
        expanded = expanded,
        isToday = isToday,
        savingRestMode = savingRestMode,
        onToggleExpand = { manualExpand = !expanded },
        onToggleRestMode = {
            if (isToday && !savingRestMode) {
                savingRestMode = true
                val targetEnable = !restActive
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            CoreRead.open(context)
                            val nextWindow = if (targetEnable) RestWindow(System.currentTimeMillis()) else null
                            if (CoreReaderState.coreAvailable && owner.isNotBlank()) {
                                store.sync(nextWindow, expectedOwner = owner)
                            } else {
                                store.set(nextWindow)
                                CoreReaderState.noteDataChanged()
                            }
                        }
                        restWindow = store.read()
                    } finally {
                        savingRestMode = false
                    }
                }
            }
        },
        onToggleSickTag = {
            val nextSick = !journalFlags.sick
            val questionsToClear = journalFlags.matchedSickQuestions
            journalFlags = journalFlags.copy(
                sick = nextSick,
                matchedSickQuestions = if (nextSick) listOf(SICK_JOURNAL_QUESTION) else emptyList(),
            )
            scope.launch {
                withContext(Dispatchers.IO) {
                    val targets = unwellToggleWriteTargets(nextSick, questionsToClear)
                    for (q in targets) {
                        runCatchingCancellable {
                            writeNativeJournalAnswer(
                                repo = viewModel.repo,
                                dayKey = selectedDate.toString(),
                                question = q,
                                answeredYes = nextSick,
                            )
                        }
                    }
                    CoreReaderState.noteDataChanged()
                }
                mutationTick++
            }
        },
        onOpenMetric = onOpenMetric,
        modifier = modifier,
    )
}

internal suspend fun loadRadarJournalFlags(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
): RadarJournalFlags = withContext(Dispatchers.IO) {
    val dayKey = selectedDate.toString()
    val entries = runCatchingCancellable {
        readMergedJournal(viewModel.repo, viewModel.activeStrapId, dayKey, dayKey)
    }.getOrNull().orEmpty()
    computeRadarJournalFlags(entries)
}

@Composable
internal fun GooseDeviationRadarPanel(
    model: GooseDeviationRadarMath.DeviationRadarUiModel,
    expanded: Boolean,
    isToday: Boolean = true,
    savingRestMode: Boolean = false,
    onToggleExpand: () -> Unit,
    onToggleRestMode: () -> Unit,
    onToggleSickTag: () -> Unit,
    onOpenMetric: (GooseMetricKey) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val badgeColor = when (model.statusTier) {
        GooseDeviationRadarMath.StatusTier.ALL_IN_RANGE -> tokens.signalRecoveryHigh
        GooseDeviationRadarMath.StatusTier.CONFOUNDER_EXPLAINED -> tokens.signalRecoveryMid
        GooseDeviationRadarMath.StatusTier.MULTI_SIGNAL_WATCH ->
            if (model.shiftedCount >= 2 || model.feverFlagged) tokens.signalRecoveryLow else tokens.signalWarning
        GooseDeviationRadarMath.StatusTier.PROTECTIVE_REST_ACTIVE -> tokens.signalStrain
    }

    if (!expanded) {
        CompactRadarSlab(
            summary = model.compactSummary,
            badge = model.statusBadge,
            badgeColor = badgeColor,
            onExpand = onToggleExpand,
            modifier = modifier,
        )
        return
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument),
    ) {
        GooseGridRule()
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onToggleExpand),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "PHYSIOLOGICAL DEVIATION RADAR",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = model.statusBadge,
                    style = GooseType.MonoLabel.copy(color = badgeColor, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = model.statusHeadline,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = model.trainingPrescription,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )

            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider()
            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "SIGNAL VS 28D BAND",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                Text(
                    text = "CENTERED ±2σ",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
            }

            Spacer(Modifier.height(8.dp))
            model.lanes.forEachIndexed { index, lane ->
                DeviationSignalLaneRow(
                    lane = lane,
                    onClick = { onOpenMetric(lane.metricKey) },
                )
                if (index < model.lanes.lastIndex) {
                    Spacer(Modifier.height(8.dp))
                }
            }

            if (model.trajectory7d.size >= 2) {
                Spacer(Modifier.height(14.dp))
                GooseHairlineDivider()
                Spacer(Modifier.height(10.dp))
                DeviationTrajectorySection(
                    headline = model.trajectoryHeadline,
                    points = model.trajectory7d,
                )
            }

            Spacer(Modifier.height(14.dp))
            ProtectiveActionToggleBar(
                isToday = isToday,
                restModeActive = model.restModeActive,
                taggedSickToday = model.taggedSickToday,
                savingRestMode = savingRestMode,
                onToggleRestMode = onToggleRestMode,
                onToggleSickTag = onToggleSickTag,
            )
        }
        GooseGridRule()
    }
}

@Composable
private fun CompactRadarSlab(
    summary: String,
    badge: String,
    badgeColor: androidx.compose.ui.graphics.Color,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument)
            .clickable(role = Role.Button, onClick = onExpand),
    ) {
        GooseGridRule()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(badgeColor),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = summary,
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = "$badge · RADAR",
                style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                maxLines = 1,
            )
        }
        GooseGridRule()
    }
}

@Composable
private fun DeviationSignalLaneRow(
    lane: GooseDeviationRadarMath.SignalDeviationLane,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val valueColor = when {
        !lane.hasData -> tokens.contentTertiary
        lane.isOutsideBand -> tokens.signalWarning
        else -> tokens.contentPrimary
    }
    val bulletModifier = remember(lane, tokens) {
        Modifier
            .fillMaxWidth()
            .height(14.dp)
            .drawWithCache {
                val trackY = size.height * 0.5f
                val bandStartX = size.width * 0.167f
                val bandWidth = size.width * 0.666f
                val centerX = size.width * 0.5f
                val markerX = (size.width * lane.normalizedPosition).coerceIn(6f, (size.width - 6f).coerceAtLeast(6f))
                val dotColor = when {
                    !lane.hasData -> tokens.contentTertiary
                    lane.isOutsideBand -> tokens.signalWarning
                    else -> tokens.signalRecoveryHigh
                }
                onDrawBehind {
                    drawRoundRect(
                        color = tokens.trackSubtle,
                        topLeft = Offset(0f, trackY - 2.dp.toPx()),
                        size = Size(size.width, 4.dp.toPx()),
                        cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                    )
                    drawRoundRect(
                        color = tokens.chartBandOptimal,
                        topLeft = Offset(bandStartX, 1.dp.toPx()),
                        size = Size(bandWidth, size.height - 2.dp.toPx()),
                        cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                    )
                    drawLine(
                        color = tokens.borderGridRule,
                        start = Offset(centerX, 0f),
                        end = Offset(centerX, size.height),
                        strokeWidth = 1.dp.toPx(),
                    )
                    if (lane.hasData) {
                        drawCircle(
                            color = tokens.chartHaloKnockout,
                            radius = 5.5.dp.toPx(),
                            center = Offset(markerX, trackY),
                        )
                        drawCircle(
                            color = dotColor,
                            radius = 4.dp.toPx(),
                            center = Offset(markerX, trackY),
                        )
                    }
                }
            }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Subtle)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 3.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = lane.label,
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                )
                if (lane.provenanceBadge != null) {
                    Spacer(Modifier.width(6.dp))
                    GooseProvenanceChip(label = lane.provenanceBadge)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = lane.deltaText,
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = lane.currentText,
                    style = GooseType.MonoValue.copy(color = valueColor),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Box(modifier = bulletModifier)
    }
}

@Composable
private fun DeviationTrajectorySection(
    headline: String,
    points: List<GooseDeviationRadarMath.DailyDeviationPoint>,
) {
    val tokens = GooseTheme.tokens
    val chartModifier = remember(points, tokens) {
        Modifier
            .fillMaxWidth()
            .height(64.dp)
            .drawWithCache {
                val maxDist = maxOf(
                    4.0,
                    (points.maxOfOrNull { it.distance } ?: 3.0) * 1.12,
                )
                val padX = 10.dp.toPx()
                val padY = 8.dp.toPx()
                val plotW = (size.width - padX * 2f).coerceAtLeast(1f)
                val plotH = (size.height - padY * 2f).coerceAtLeast(1f)
                val thresholdY = padY + plotH * (1f - (IllnessDistance.distanceThreshold / maxDist).toFloat())

                val path = Path()
                val coords = points.mapIndexed { idx, pt ->
                    val x = if (points.size == 1) padX + plotW * 0.5f
                    else padX + plotW * (idx.toFloat() / (points.size - 1).toFloat())
                    val y = padY + plotH * (1f - (pt.distance.coerceIn(0.0, maxDist) / maxDist).toFloat())
                    Offset(x, y)
                }
                coords.forEachIndexed { idx, c ->
                    if (idx == 0) path.moveTo(c.x, c.y) else path.lineTo(c.x, c.y)
                }
                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()), 0f)
                val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

                onDrawBehind {
                    drawRect(
                        color = tokens.chartBandOptimal,
                        topLeft = Offset(padX, thresholdY),
                        size = Size(plotW, (padY + plotH - thresholdY).coerceAtLeast(0f)),
                    )
                    drawLine(
                        color = tokens.signalWarning.copy(alpha = 0.55f),
                        start = Offset(padX, thresholdY),
                        end = Offset(padX + plotW, thresholdY),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dashEffect,
                    )
                    drawPath(
                        path = path,
                        color = tokens.contentSecondary,
                        style = stroke,
                    )
                    coords.forEachIndexed { idx, c ->
                        val pt = points[idx]
                        val dotCol = if (pt.fires || pt.distance >= IllnessDistance.distanceThreshold) {
                            tokens.signalWarning
                        } else {
                            tokens.signalRecoveryHigh
                        }
                        drawCircle(color = tokens.chartHaloKnockout, radius = 4.5.dp.toPx(), center = c)
                        drawCircle(color = dotCol, radius = 3.2.dp.toPx(), center = c)
                    }
                }
            }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "7D MULTIVARIATE TRAJECTORY",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
            Text(
                text = "2.5σ GATE",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = headline,
            style = GooseType.Caption.copy(color = tokens.contentSecondary),
        )
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = chartModifier.semantics {
                contentDescription = "7-day multivariate vital deviation trajectory: $headline"
            },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            points.forEach { pt ->
                Text(
                    text = pt.dayLabel,
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                )
            }
        }
    }
}

@Composable
private fun ProtectiveActionToggleBar(
    isToday: Boolean,
    restModeActive: Boolean,
    taggedSickToday: Boolean,
    savingRestMode: Boolean,
    onToggleRestMode: () -> Unit,
    onToggleSickTag: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (isToday) {
            val restBg = if (restModeActive) tokens.surfaceDockActive else tokens.surfaceSlab
            val restBorder = if (restModeActive) tokens.signalStrain else tokens.borderGridRule
            val restInk = if (restModeActive) tokens.contentPrimary else tokens.contentSecondary
            Box(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 40.dp)
                    .clip(GooseShapes.Control)
                    .background(restBg)
                    .border(1.dp, restBorder, GooseShapes.Control)
                    .clickable(enabled = !savingRestMode, role = Role.Switch, onClick = onToggleRestMode)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (restModeActive) "Rest Mode Active" else "Enable Rest Mode",
                    style = GooseType.TabularSmall.copy(color = restInk),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        val sickBg = if (taggedSickToday) tokens.surfaceDockActive else tokens.surfaceSlab
        val sickBorder = if (taggedSickToday) tokens.signalWarning else tokens.borderGridRule
        val sickInk = if (taggedSickToday) tokens.contentPrimary else tokens.contentSecondary
        val sickLabel = sickToggleLabel(taggedSick = taggedSickToday, isToday = isToday)
        Box(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 40.dp)
                .clip(GooseShapes.Control)
                .background(sickBg)
                .border(1.dp, sickBorder, GooseShapes.Control)
                .clickable(role = Role.Switch, onClick = onToggleSickTag)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = sickLabel,
                style = GooseType.TabularSmall.copy(color = sickInk),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
