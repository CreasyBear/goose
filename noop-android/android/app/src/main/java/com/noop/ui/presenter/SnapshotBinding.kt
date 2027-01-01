package com.noop.ui.presenter

import com.noop.domain.GooseSessionClocks
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.NoopApplication
import com.noop.ProcessSampleSession
import com.noop.data.GOOSE_PREWARM_SETTLE_MS
import com.noop.data.GoosePrewarmStep
import com.noop.data.GoosePrewarmValue
import com.noop.data.GooseScreenSnapshotCache
import com.noop.data.GooseSnapshotIdentity
import com.noop.data.GooseSnapshotKeyInputs
import com.noop.data.GooseSnapshotKeys
import com.noop.data.GooseStoreGateway
import com.noop.data.ToolsAndMoreStore
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.buildGoosePrewarmSteps
import com.noop.data.runGoosePrewarm
import com.noop.domain.DatasetKey
import com.noop.domain.GooseChartRange
import com.noop.domain.logicalDayNow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.ui.AppViewModel
import com.noop.ui.sleep.approxBytes
import com.noop.ui.sleep.loadGooseSleepSnapshot
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.today.TodayHeroCommitToken
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.trends.approxBytes
import com.noop.ui.trends.loadTrendsExplorerSnapshot
import com.noop.ui.trends.loadTrendsRowsSnapshot
import com.noop.ui.trends.trendsRowsSnapshotKey
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

@Composable
internal fun rememberGooseSnapshotKeyInputs(viewModel: AppViewModel): GooseSnapshotKeyInputs {
    val coreRevision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val storeRevision by GooseStoreGateway.storeRevisionFlow().collectAsStateWithLifecycle()
    val foodRevision by GooseStoreGateway.foodWriteRevisionsFlow().collectAsStateWithLifecycle()
    val generation by TrendsAndPhysiologyStore.biohackRevision.collectAsStateWithLifecycle()
    val activeStrapId by viewModel.activeStrapIdFlow.collectAsStateWithLifecycle()
    val epoch by viewModel.gooseSnapshots.localEpochChanges.collectAsStateWithLifecycle()
    val sampleSessionFlow = remember(viewModel) {
        NoopApplication.writerAdmissionOrNull(viewModel.getApplication())?.sampleSession
    }
    val sampleSession = sampleSessionFlow?.collectAsStateWithLifecycle()?.value ?: ProcessSampleSession()
    val sampleToken = if (sampleSession.active) "sample:${sampleSession.sessionGeneration}" else "live"
    return GooseSnapshotKeyInputs(
        zoneId = GooseSessionClocks.current().zone.id,
        readerScope = GooseStoreGateway.readerScopeToken() + "|" + (activeStrapId ?: viewModel.activeStrapId),
        coreRevision = coreRevision,
        biohackGeneration = generation,
        foodRevision = foodRevision,
        localEpoch = epoch,
        storeRevision = storeRevision,
        sampleSessionToken = sampleToken,
        sampleMutationRevision = if (sampleSession.active) sampleSession.mutationRevision else 0L,
    )
}

internal fun GooseScreenSnapshotCache.Key.canCacheBiohackLoad(startGeneration: Long): Boolean =
    biohackGeneration == startGeneration && startGeneration == ToolsAndMoreStore.currentBiohackGeneration()

internal fun GooseScreenSnapshotCache.Key.matchesCurrentToday(
    cache: GooseScreenSnapshotCache,
    context: Context? = null,
): Boolean {
    val sampleMatches = if (context != null) {
        val session = NoopApplication.writerAdmissionOrNull(context)?.sampleSession?.value
        val activeToken = if (session?.active == true) "sample:${session.sessionGeneration}" else "live"
        val activeRev = if (session?.active == true) "|sm:${session.mutationRevision}" else ""
        readerScope.endsWith("|$activeToken") && (activeRev.isEmpty() || variant.endsWith(activeRev))
    } else {
        true
    }
    return sampleMatches && coreRevision == ToolsAndMoreStore.currentDataRevision() &&
        foodRevision == GooseStoreGateway.foodWriteRevisionValue() &&
        biohackGeneration == ToolsAndMoreStore.currentBiohackGeneration() &&
        localEpoch == cache.localEpoch
}

internal fun resolveTodayExpectedDatasetKey(
    activeStrapId: String,
    selectedDate: LocalDate,
    zone: ZoneId,
    key: GooseScreenSnapshotCache.Key,
): DatasetKey = DatasetKey(
    sourceIdentity = "${activeStrapId.ifBlank { "core" }}|${key.readerScope.substringAfterLast('|', "live")}",
    metricKey = "today",
    windowKey = selectedDate.toString(),
    zoneId = zone.id,
    revision = key.coreRevision,
)

@Composable
internal fun <T : Any> rememberGooseSnapshot(
    cache: GooseScreenSnapshotCache,
    key: GooseScreenSnapshotCache.Key,
    identity: GooseSnapshotIdentity = GooseSnapshotIdentity(emptyList()),
): MutableState<T?> = remember(cache, key.readerScope, key.zoneId) {
    mutableStateOf(cache.peek<T>(key, identity.inputs)?.value)
}

internal suspend fun <T : Any> GooseScreenSnapshotCache.loadSnapshot(
    key: GooseScreenSnapshotCache.Key,
    identity: GooseSnapshotIdentity = GooseSnapshotIdentity(emptyList()),
    approxBytes: (T) -> Long,
    load: suspend () -> T,
): T {
    peek<T>(key, identity.inputs)?.takeIf { it.fresh }?.let { return it.value }
    val loaded = load()
    currentCoroutineContext().ensureActive()
    put(key, loaded, approxBytes(loaded), identity.inputs)
    return loaded
}

internal data class TodayCachedState(
    val snapshot: GooseTodaySnapshot,
    val heroCommitToken: TodayHeroCommitToken?,
    val lastSecondaryCommitToken: TodayHeroCommitToken?,
    val secondaryComplete: Boolean,
)

internal fun sleepSnapshotKey(inputs: GooseSnapshotKeyInputs, date: LocalDate, today: LocalDate, napDetectionOn: Boolean) =
    GooseSnapshotKeys.sleep(inputs, date.toEpochDay(), today.toEpochDay(), napDetectionOn)

internal fun trendsSnapshotKey(
    inputs: GooseSnapshotKeyInputs, date: LocalDate, today: LocalDate,
    metric: GooseMetricKey, range: GooseChartRange, personalStressBaseline: Boolean, displayUnits: String,
) = GooseSnapshotKeys.trends(inputs, date.toEpochDay(), today.toEpochDay(), "$metric|$displayUnits", range.toString(), personalStressBaseline)

@Composable
internal fun GooseSnapshotPrewarmEffect(viewModel: AppViewModel, selectedDate: LocalDate, enabled: Boolean) {
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val inputs = rememberGooseSnapshotKeyInputs(viewModel).copy(biohackGeneration = 0L, foodRevision = 0L)
    val napDetectionOn by viewModel.napDetectionEnabled.collectAsStateWithLifecycle()
    val personalStressBaseline = NoopPrefs.stressPersonalBaseline(context)
    LaunchedEffect(owner, selectedDate, inputs, napDetectionOn, personalStressBaseline, enabled) {
        if (!enabled) return@LaunchedEffect
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay(GOOSE_PREWARM_SETTLE_MS)
            val zone = ZoneId.of(inputs.zoneId)
            val today = logicalDayNow(zone)
            val steps = buildGoosePrewarmSteps(
                sleep = if (napDetectionOn) null else GoosePrewarmStep(sleepSnapshotKey(inputs, selectedDate, today, false)) {
                    val loaded = loadGooseSleepSnapshot(context, viewModel, selectedDate, false)
                    GoosePrewarmValue(loaded, loaded.approxBytes())
                },
                trends = GoosePrewarmStep(trendsSnapshotKey(
                    inputs, selectedDate, today, GooseMetricKey.Charge, GooseChartRange.D7, personalStressBaseline,
                    GooseMetricSeriesLoader.displayUnitsKey(context),
                )) {
                    val loaded = loadTrendsExplorerSnapshot(
                        context, viewModel, selectedDate, GooseMetricKey.Charge, GooseChartRange.D7, inputs.coreRevision, zone,
                    )
                    GoosePrewarmValue(loaded, loaded.approxBytes())
                },
                trendsRows = GoosePrewarmStep(trendsRowsSnapshotKey(inputs, selectedDate, today)) {
                    val loaded = loadTrendsRowsSnapshot(context, viewModel, selectedDate, inputs.coreRevision, zone)
                    GoosePrewarmValue(loaded, loaded.approxBytes())
                },
            )
            runGoosePrewarm(steps, viewModel.gooseSnapshots)
        }
    }
}

@Composable
internal fun rememberTodaySnapshotKey(
    viewModel: AppViewModel, date: LocalDate, today: LocalDate, zone: ZoneId, activeStrapId: String,
): GooseScreenSnapshotCache.Key {
    val inputs = rememberGooseSnapshotKeyInputs(viewModel).copy(
        zoneId = zone.id, readerScope = GooseStoreGateway.readerScopeToken() + "|" + activeStrapId,
    )
    val context = LocalContext.current
    val variant = "${NoopPrefs.stressPersonalBaseline(context)}|${ProfileStore.from(context).snapshotProfileVariant()}"
    return GooseSnapshotKeys.today(inputs, date.toEpochDay(), today.toEpochDay(), variant)
}

internal fun GooseScreenSnapshotCache.putToday(
    key: GooseScreenSnapshotCache.Key,
    snapshot: GooseTodaySnapshot?,
    hero: TodayHeroCommitToken?,
    secondary: TodayHeroCommitToken?,
) {
    if (snapshot == null) return
    put(key, TodayCachedState(snapshot, hero, secondary, hero != null && hero == secondary),
        8_192L + 128L * (snapshot.hrPoints.size + snapshot.todayPkActivities.size + snapshot.pendingSchedules.size) +
            64L * (snapshot.dayProfile?.hrSamples?.size ?: 0))
}

internal fun ProfileStore.snapshotProfileVariant(): String = "$sex|$age|$weightKg|$heightCm|$hrMax"

internal fun GooseSnapshotKeyInputs.weekReadIsCurrent(): Boolean =
    com.noop.data.weekReadIsCurrent(coreRevision, biohackGeneration, foodRevision)
