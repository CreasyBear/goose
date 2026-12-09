package com.noop.ui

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
import com.noop.biohack.BiohackMutationSignal
import com.noop.core.CoreFood
import com.noop.core.CoreReaderState
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.ui.designsystem.GooseChartRange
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
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val storeRevision by CoreReaderState.storeRevision.collectAsStateWithLifecycle()
    val foodRevision by CoreFood.writeRevisions.collectAsStateWithLifecycle()
    val generation by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val activeStrapId by viewModel.activeStrapIdFlow.collectAsStateWithLifecycle()
    val epoch by viewModel.gooseSnapshots.localEpochChanges.collectAsStateWithLifecycle()
    return GooseSnapshotKeyInputs(
        zoneId = ZoneId.systemDefault().id,
        readerScope = CoreReaderState.readerScopeToken() + "|" + (activeStrapId ?: viewModel.activeStrapId),
        coreRevision = coreRevision,
        biohackGeneration = generation,
        foodRevision = foodRevision,
        localEpoch = epoch,
        storeRevision = storeRevision,
    )
}

// A load may overlap an external commit or reconcile its own food-derived rows.
internal fun GooseScreenSnapshotCache.Key.canCacheBiohackLoad(startGeneration: Long): Boolean =
    biohackGeneration == startGeneration && startGeneration == BiohackMutationSignal.generation.value

internal fun GooseScreenSnapshotCache.Key.matchesCurrentToday(cache: GooseScreenSnapshotCache): Boolean =
    coreRevision == CoreReaderState.dataRevision.value && foodRevision == CoreFood.writeRevision &&
        biohackGeneration == BiohackMutationSignal.generation.value && localEpoch == cache.localEpoch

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
        zoneId = zone.id, readerScope = CoreReaderState.readerScopeToken() + "|" + activeStrapId,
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

internal fun estimateGooseTrainingBytes(
    snapshot: com.noop.core.CoreTraining.Snapshot?,
    report: com.noop.core.CoreTrainingReports.Strength?,
): Long {
    val snapshotSets = snapshot?.sessions.orEmpty().sumOf { session -> session.lines.sumOf { it.sets.size.toLong() } }
    val reportSets = report?.recentSessions.orEmpty().sumOf { session -> session.exercises.sumOf { it.sets.size.toLong() } }
    val points = report?.exercise?.points.orEmpty().size.toLong()
    return 256L * (snapshotSets + reportSets + points + snapshot?.exercises.orEmpty().size)
}
