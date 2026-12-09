package com.noop.ui.recovery

import com.noop.analytics.ChargeTermProvenance
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.RecoveryTier
import com.noop.ui.RecoveryUiState
import com.noop.ui.designsystem.*
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.prefs.UnitPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.logicalDayNow
import com.noop.ui.readMergedJournal
import com.noop.ui.writeNativeJournalAnswer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

@Composable
internal fun rememberTodayDeviationRadarModel(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    recoveryState: RecoveryUiState,
    isToday: Boolean,
    skinTempDevOverride: Double? = null,
    preloadedHcSpo2ByDay: Map<String, Double>? = null,
): Pair<GooseDeviationRadarMath.DeviationRadarUiModel, Map<String, Double>> {
    val context = LocalContext.current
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
    val effectiveSkinOverride = skinTempDevOverride ?: scored?.skinTempDevC
    val radarModel = remember(
        selectedDate,
        days,
        hcSpo2ByDay,
        restActive,
        journalFlags,
        scored?.feverFlagged,
        effectiveSkinOverride,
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
            skinTempDevOverride = effectiveSkinOverride,
            recoveryTier = scored?.tier,
            temp = UnitPrefs.temperature(context),
        )
    }
    return radarModel to hcSpo2ByDay
}

@Composable
internal fun TodayVitalsAlert(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    recoveryState: RecoveryUiState,
    isToday: Boolean,
    onOpenRecovery: () -> Unit,
    preloadedHcSpo2ByDay: Map<String, Double>? = null,
    preloadedModel: GooseDeviationRadarMath.DeviationRadarUiModel? = null,
) {
    val tokens = GooseTheme.tokens
    val radarModel = preloadedModel
        ?: rememberTodayDeviationRadarModel(
            viewModel = viewModel,
            selectedDate = selectedDate,
            recoveryState = recoveryState,
            isToday = isToday,
            preloadedHcSpo2ByDay = preloadedHcSpo2ByDay,
        ).first

    val banner = remember(recoveryState, radarModel) {
        resolveTodayAnomalyBanner(recoveryState, radarModel)
    }

    if (banner != null) {
        Spacer(Modifier.height(GooseSpacing.S12))
        GooseHairlineDivider()
        GooseStatusStrip(
            title = banner.title,
            detail = banner.detail,
            dotColor = if (banner.isAlertTone) tokens.signalRecoveryLow else tokens.signalWarning,
            actionLabel = "Details",
            onAction = onOpenRecovery,
        )
        GooseHairlineDivider()
    } else if (isToday) {
        GooseRestModeControl(toggle = false)
    }
}

@Composable
internal fun VitalsInRangeHost(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    feverFlagged: Boolean = false,
    skinTempDevOverride: Double? = null,
    recoveryTier: RecoveryTier? = null,
    onOpenMetric: (GooseMetricKey) -> Unit,
    modifier: Modifier = Modifier,
    preloadedHcSpo2ByDay: Map<String, Double>? = null,
    preloadedJournalFlags: RadarJournalFlags? = null,
    terms: Map<String, com.noop.analytics.ChargeTermProvenance> = emptyMap(),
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
            temp = UnitPrefs.temperature(context),
        )
    }

    VitalsInRange(
        model = radarModel,
        isToday = isToday,
        savingRestMode = savingRestMode,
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
        terms = terms,
        temp = UnitPrefs.temperature(context),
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

