package com.noop.ui.recovery

import com.noop.ui.presenter.rememberGooseSnapshotKeyInputs

import com.noop.domain.RecoveryTier

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.ChargeTermProvenance
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.GooseSessionClocks
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.RecoveryUiState
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.trends.GooseMetricKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

internal data class DeviationRadarController(
    val model: GooseDeviationRadarMath.DeviationRadarUiModel,
    val isToday: Boolean,
    val savingRestMode: Boolean,
    val tempUnit: TemperatureUnit,
    val onToggleRestMode: () -> Unit,
    val onToggleSickTag: () -> Unit,
    val restFailed: Boolean = false,
    val sickNote: String? = null,
)

/** How far back a usual range on these pages looks. */
private const val RANGE_LOOKBACK_DAYS = 365L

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
    val coreRevision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val hcSpo2ByDay = preloadedHcSpo2ByDay
        ?: rememberHealthConnectSpo2ByDay(viewModel = viewModel, anchorDate = selectedDate)

    var journalFlags by remember(selectedDate) { mutableStateOf(RadarJournalFlags()) }
    LaunchedEffect(selectedDate, coreRevision) {
        journalFlags = loadRadarJournalFlags(viewModel, selectedDate)
    }

    val prefs = remember(context) { NoopPrefs.of(context) }
    val store = remember(prefs) { GooseRestMode(prefs) }
    val owner = remember(coreRevision) { TrendsAndPhysiologyStore.activeDeviceId() }
    var restWindow by remember(store, owner) { mutableStateOf(store.read()) }
    DisposableEffect(store, owner) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == GooseRestMode.KEY) restWindow = store.read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        restWindow = store.read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val reading = GooseSessionClocks.current().capture()
    val restActive = isRestModeActiveForDate(
        window = restWindow,
        selectedDate = selectedDate,
        today = if (isToday) selectedDate else reading.logicalDay,
        nowEpochMs = reading.epochMs,
        zone = reading.zone,
    )

    // Keyed on the Rest window too: the core leaves its days out.
    val excludedDays by produceState<Set<String>?>(emptySet(), selectedDate, coreRevision, restWindow) {
        value = TrendsAndPhysiologyStore.readDaysLeftOut(
            selectedDate.minusDays(RANGE_LOOKBACK_DAYS), selectedDate.minusDays(1))
    }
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
        excludedDays,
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
            excludedDays = excludedDays,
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
        GooseState(
            StateSpec(
                kind = StateSpec.Kind.StatusBanner,
                message = listOfNotNull(banner.title, banner.detail).joinToString(" · "),
                action = com.noop.ui.designsystem.Action("open_recovery_anomaly", "Open Recovery"),
                status = if (banner.isAlertTone) StateSpec.Status.Warning else StateSpec.Status.Calibration,
            ),
        ) {
            onOpenRecovery()
        }
    } else if (isToday) {
        GooseRestModeControl(toggle = false)
    }
}

@Composable
internal fun rememberDeviationRadarController(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    feverFlagged: Boolean = false,
    skinTempDevOverride: Double? = null,
    recoveryTier: RecoveryTier? = null,
    preloadedHcSpo2ByDay: Map<String, Double>? = null,
    preloadedJournalFlags: RadarJournalFlags? = null,
    /** The day as the page above reads it, so a vital is one number on the whole page. */
    coreDay: com.noop.data.CoreReadDay? = null,
): DeviationRadarController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isSample = remember(context) { GooseSampleSandbox.isSampleActive(context) }
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val days = remember(recentDays, coreDay) { withCoreVitals(recentDays, coreDay) }
    val coreRevision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val hcSpo2ByDay = preloadedHcSpo2ByDay
        ?: rememberHealthConnectSpo2ByDay(viewModel = viewModel, anchorDate = selectedDate)

    var mutationTick by remember(selectedDate) { mutableIntStateOf(0) }
    var handledMutationTick by remember(selectedDate) { mutableIntStateOf(0) }
    var journalFlags by remember(selectedDate, preloadedJournalFlags) {
        mutableStateOf(preloadedJournalFlags ?: RadarJournalFlags())
    }
    LaunchedEffect(selectedDate, coreRevision, mutationTick, preloadedJournalFlags != null, isSample) {
        if (!isSample && shouldLoadChildRadarJournalFlags(preloadedJournalFlags != null, mutationTick, handledMutationTick)) {
            journalFlags = loadRadarJournalFlags(viewModel, selectedDate)
            handledMutationTick = mutationTick
        }
    }

    val prefs = remember(context) { NoopPrefs.of(context) }
    val store = remember(prefs) { GooseRestMode(prefs) }
    val owner = remember(coreRevision, isSample) { if (isSample) "" else TrendsAndPhysiologyStore.activeDeviceId() }
    var restWindow by remember(store, owner, isSample) { mutableStateOf(if (isSample) null else store.read()) }
    var sampleRestActive by remember(selectedDate, isSample) { mutableStateOf(false) }
    var savingRestMode by remember { mutableStateOf(false) }
    var restFailed by remember(selectedDate) { mutableStateOf(false) }
    var sickNote by remember(selectedDate) { mutableStateOf<String?>(null) }

    LaunchedEffect(store, owner, isSample) {
        if (isSample) return@LaunchedEffect
        withContext(Dispatchers.IO + GooseSessionClocks.current().capture().element()) {
            TrendsAndPhysiologyStore.openCoreRead(context)
            store.sync(null, adoptLegacy = true, expectedOwner = owner)
        }
        restWindow = store.read()
    }
    DisposableEffect(store, owner, isSample) {
        if (isSample) return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == GooseRestMode.KEY) restWindow = store.read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        restWindow = store.read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val clock = GooseSessionClocks.current()
    val reading = clock.capture()
    val isToday = selectedDate == reading.logicalDay
    val liveRestActive by produceState(restWindow?.active(reading.epochMs) == true, restWindow, isSample) {
        if (isSample) {
            value = false
            return@produceState
        }
        val w = restWindow
        value = w?.active(clock.nowMs()) == true
        if (value && w?.expiresAtEpochMs != null) {
            delay((w.expiresAtEpochMs - clock.nowMs()).coerceAtLeast(0L))
            value = w.active(clock.nowMs())
        }
    }
    val restActive = if (isSample) {
        isToday && sampleRestActive
    } else {
        isRestModeActiveForDate(
            window = restWindow,
            selectedDate = selectedDate,
            today = reading.logicalDay,
            nowEpochMs = reading.epochMs,
            zone = reading.zone,
        ) && (!isToday || liveRestActive)
    }

    val excludedDays by produceState<Set<String>?>(emptySet(), selectedDate, coreRevision, restWindow, isSample) {
        value = if (isSample) emptySet() else TrendsAndPhysiologyStore.readDaysLeftOut(
            selectedDate.minusDays(RANGE_LOOKBACK_DAYS), selectedDate.minusDays(1))
    }
    val tempUnit = remember(context) { UnitPrefs.temperature(context) }
    val radarModel = remember(
        selectedDate,
        days,
        hcSpo2ByDay,
        restActive,
        journalFlags,
        feverFlagged,
        skinTempDevOverride,
        recoveryTier,
        tempUnit,
        excludedDays,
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
            temp = tempUnit,
            excludedDays = excludedDays,
        )
    }

    return DeviationRadarController(
        model = radarModel,
        isToday = isToday,
        savingRestMode = savingRestMode,
        tempUnit = tempUnit,
        restFailed = restFailed,
        sickNote = sickNote,
        onToggleRestMode = {
            if (isSample) {
                if (isToday) sampleRestActive = !sampleRestActive
            } else if (isToday && !savingRestMode) {
                savingRestMode = true
                restFailed = false
                val targetEnable = !restActive
                val tap = clock.capture()
                scope.launch(GooseSessionClocks.element(clock)) {
                    try {
                        restFailed = !withContext(Dispatchers.IO) {
                            TrendsAndPhysiologyStore.openCoreRead(context)
                            val nextWindow = if (targetEnable) RestWindow(tap.epochMs) else null
                            if (TrendsAndPhysiologyStore.isCoreAvailable && owner.isNotBlank()) {
                                store.sync(nextWindow, expectedOwner = owner, reading = tap)
                            } else {
                                store.set(nextWindow)
                                TrendsAndPhysiologyStore.noteDataChanged()
                                true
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
            if (isSample) {
                val nextSick = !journalFlags.sick
                journalFlags = journalFlags.copy(
                    sick = nextSick,
                    matchedSickQuestions = if (nextSick) listOf(SICK_JOURNAL_QUESTION) else emptyList(),
                )
            } else {
                val before = journalFlags
                journalFlags = before.copy(sick = !before.sick)
                scope.launch {
                    val pressed = pressStoredSickTag(viewModel, selectedDate, before)
                    journalFlags = pressed.flags
                    sickNote = pressed.note
                    mutationTick++
                }
            }
        },
    )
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
    terms: Map<String, ChargeTermProvenance> = emptyMap(),
    coreDay: com.noop.data.CoreReadDay? = null,
) {
    val controller = rememberDeviationRadarController(
        selectedDate = selectedDate,
        viewModel = viewModel,
        feverFlagged = feverFlagged,
        skinTempDevOverride = skinTempDevOverride,
        recoveryTier = recoveryTier,
        preloadedHcSpo2ByDay = preloadedHcSpo2ByDay,
        preloadedJournalFlags = preloadedJournalFlags,
        coreDay = coreDay,
    )
    VitalsInRange(
        model = controller.model,
        isToday = controller.isToday,
        savingRestMode = controller.savingRestMode,
        onToggleRestMode = controller.onToggleRestMode,
        onToggleSickTag = controller.onToggleSickTag,
        onOpenMetric = onOpenMetric,
        modifier = modifier,
        terms = terms,
        temp = controller.tempUnit,
        restFailed = controller.restFailed,
        sickNote = controller.sickNote,
    )
}

/** The merged rows with [coreDay]'s own vitals in its row, so Vitals and the tiles above it never print two numbers for one night. */
internal fun withCoreVitals(days: List<com.noop.data.DailyMetric>, coreDay: com.noop.data.CoreReadDay?): List<com.noop.data.DailyMetric> {
    if (coreDay == null) return days
    return days.map { row ->
        if (row.day != coreDay.day) row else row.copy(
            restingHr = coreDay.restingHr ?: row.restingHr,
            avgHrv = coreDay.hrv ?: row.avgHrv,
            respRateBpm = coreDay.respRate ?: row.respRateBpm,
        )
    }
}

internal suspend fun loadRadarJournalFlags(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
): RadarJournalFlags = withContext(Dispatchers.IO) {
    if (GooseSampleSandbox.isSampleActive(viewModel.getApplication())) {
        return@withContext RadarJournalFlags()
    }
    val dayKey = selectedDate.toString()
    val repoRef = viewModel.let { it.repo }
    val entries = TrendsAndPhysiologyStore.readMergedJournalEntries(
        repo = repoRef,
        activeStrapId = viewModel.activeStrapId,
        fromIso = dayKey,
        toIso = dayKey,
    )
    computeRadarJournalFlags(entries)
}
