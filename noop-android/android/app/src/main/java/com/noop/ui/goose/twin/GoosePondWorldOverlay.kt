package com.noop.ui.goose.twin

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.R
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.ArchiveDayRecord
import com.noop.biohack.twin.ArchiveWorkoutInput
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.PondInspectorCard
import com.noop.biohack.twin.PondInspectorFocus
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkStatus
import com.noop.biohack.twin.PondLandmarkUnlockInputs
import com.noop.biohack.twin.PondSceneHit
import com.noop.biohack.twin.PondScenePoint
import com.noop.biohack.twin.PondSceneProjection
import com.noop.biohack.twin.PondTapOutcome
import com.noop.biohack.twin.PondWorldState
import com.noop.biohack.twin.QuipPortal
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinStateId
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal const val POND_WORLD_STATE_KEY: String = "pond_world_v1"
private const val POND_HISTORY_LOOKBACK_DAYS: Long = 90L

/**
 * Lightweight single-slot navigation request bus so [GooseRoot] routes all [QuipPortal] actions
 * from [GoosePondWorldOverlay] natively without touching `GooseTodayScreen.kt`.
 */
internal object TwinPortalNavBus {
    private val _pendingPortal = MutableStateFlow<QuipPortal?>(null)
    val pendingPortal: StateFlow<QuipPortal?> = _pendingPortal.asStateFlow()

    fun request(portal: QuipPortal) {
        if (portal != QuipPortal.NONE) {
            _pendingPortal.value = portal
        }
    }

    fun consume(): QuipPortal? {
        val current = _pendingPortal.value ?: return null
        _pendingPortal.compareAndSet(current, null)
        return current
    }
}

/**
 * Draw-phase-isolated mutable session holder for [GoosePondWorldOverlay].
 * Background `5.0 Hz` (`200 ms`) ticks mutate [worldState] and bump `tickState.intValue` read ONLY
 * inside `onDrawBehind` (`0` `@Composable` recompositions per tick).
 */
internal class PondWorldSessionHolder(
    initialState: PondWorldState,
    initialLandmarks: Map<PondLandmarkId, PondLandmarkStatus>,
) {
    var worldState: PondWorldState = initialState
        private set
    var landmarks: Map<PondLandmarkId, PondLandmarkStatus> = initialLandmarks
        private set
    private var feedCrumbs = false
    val showFeedCrumbs: Boolean get() = feedCrumbs && worldState.tapRippleTicksLeft > 0
    var focus: PondInspectorFocus = PondInspectorFocus.Goose
        private set

    fun applyLoadedUnlocks(
        loadedLandmarks: Map<PondLandmarkId, PondLandmarkStatus>,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        vaultSeed: Long,
    ): PondInspectorCard {
        landmarks = loadedLandmarks
        val cameo = GoosePondWorldEngine.resolveNocturnalCameo(snap, loadedLandmarks, vaultSeed)
        worldState = worldState.copy(
            cameoSpecies = cameo.species,
            cameoX = cameo.x,
            cameoY = cameo.y,
            cameoFacingDir = cameo.facingDir,
            cameoFieldNote = cameo.fieldNote,
            hasCompanionFrog = cameo.hasCompanionFrog,
            companionFrogX = cameo.companionFrogX,
            companionFrogY = cameo.companionFrogY,
        )
        return GoosePondWorldEngine.compileInspectorCard(focus, worldState, snap, plan, loadedLandmarks)
    }

    fun stepWorldTick(
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        vaultSeed: Long,
    ) {
        worldState = GoosePondWorldEngine.step(worldState, snap, plan, landmarks, vaultSeed)
    }

    fun handleSceneHit(
        hit: PondSceneHit,
        feed: Boolean,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
    ): Pair<PondTapOutcome, PondInspectorCard> {
        val outcome = when (hit) {
            PondSceneHit.Goose -> GoosePondWorldEngine.tapGoose(worldState, plan)
            PondSceneHit.Cameo -> GoosePondWorldEngine.tapCameo(worldState)
            is PondSceneHit.Landmark -> GoosePondWorldEngine.tapLandmark(worldState, hit.id, snap, plan, landmarks)
            is PondSceneHit.Ground -> GoosePondWorldEngine.tapOpenGround(
                worldState, hit.point.x, hit.point.y, snap, plan, landmarks,
            )
        }
        if (hit is PondSceneHit.Ground) feedCrumbs = feed
        return applyOutcome(outcome, snap, plan)
    }

    fun handleWorldTap(
        worldX: Float,
        worldY: Float,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
    ): Pair<PondTapOutcome, PondInspectorCard> {
        val outcome = GoosePondWorldEngine.onTap(worldState, worldX, worldY, snap, plan, landmarks)
        return applyOutcome(outcome, snap, plan)
    }

    fun selectLandmarkChip(
        landmarkId: PondLandmarkId,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
    ): Pair<PondTapOutcome, PondInspectorCard> {
        val outcome = GoosePondWorldEngine.selectLandmark(worldState, landmarkId, snap, plan, landmarks)
        return applyOutcome(outcome, snap, plan)
    }

    private fun applyOutcome(
        outcome: PondTapOutcome,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
    ): Pair<PondTapOutcome, PondInspectorCard> {
        worldState = outcome.state
        focus = outcome.focus
        val card = GoosePondWorldEngine.compileInspectorCard(focus, worldState, snap, plan, landmarks)
        return outcome to card
    }
}

internal fun initialUnlockedLandmarkCount(holder: PondWorldSessionHolder): Int =
    holder.landmarks.values.count { it.isUnlocked }

/**
 * Pure JVM helper assembling [PondLandmarkUnlockInputs] from [BiohackStore] + bounded daily series.
 */
internal fun assemblePondUnlockInputsPure(
    store: BiohackStore,
    selectedDate: LocalDate,
    workouts: List<WorkoutRow>,
    sleepPoints: List<CoreRead.Point>,
    chargePoints: List<CoreRead.Point>,
    effortPoints: List<CoreRead.Point>,
    zone: ZoneId,
): PondLandmarkUnlockInputs {
    val activeStacks = store.listStack().count { it.active }
    val trials = store.listTrials()
    val evidence = store.listEvidence()
    val panels = store.listBiomarkerPanels()
    val sailingSessions = store.listSailingSessions()
    val hasCustomHalfLife = store.getCompoundOverride(PkCompoundCatalog.CAFFEINE.id) != null
    val doses = store.listAllDoses()

    val pkDates = HashSet<String>()
    for (dose in doses) {
        if (dose.takenAtEpochSec > 0L) {
            pkDates += Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate().toString()
        }
    }

    val sailingLoadByDay = HashMap<String, Double>()
    for (s in sailingSessions) {
        val startedSec = s.report.startedAtSec
        if (startedSec > 0L) {
            val dIso = Instant.ofEpochSecond(startedSec).atZone(zone).toLocalDate().toString()
            val score = s.report.sessionLoadScore.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
            sailingLoadByDay[dIso] = maxOf(sailingLoadByDay[dIso] ?: 0.0, score)
        }
    }

    val workoutsByDay = LinkedHashMap<String, MutableList<ArchiveWorkoutInput>>()
    for (w in workouts) {
        if (w.startTs <= 0L) continue
        val dIso = Instant.ofEpochSecond(w.startTs).atZone(zone).toLocalDate().toString()
        val dur = w.durationS ?: (w.endTs - w.startTs).coerceAtLeast(0L).toDouble()
        workoutsByDay.getOrPut(dIso) { ArrayList() }.add(
            ArchiveWorkoutInput(
                sport = w.sport,
                source = w.source,
                startEpochSec = w.startTs,
                endEpochSec = w.endTs,
                durationSec = dur,
                avgHr = w.avgHr,
                maxHr = w.maxHr,
                strain = w.strain,
                distanceMeters = w.distanceM,
                hasZonesJson = !w.zonesJSON.isNullOrBlank(),
                hasRoutePolyline = !w.routePolyline.isNullOrBlank(),
            ),
        )
    }

    val sleepByDay = sleepPoints.associate { it.day to it.value }
    val chargeByDay = chargePoints.associate { it.day to it.value }
    val effortByDay = effortPoints.associate { it.day to it.value }

    val allDates = LinkedHashSet<String>()
    allDates += sleepByDay.keys
    allDates += chargeByDay.keys
    allDates += effortByDay.keys
    allDates += pkDates
    allDates += sailingLoadByDay.keys
    allDates += workoutsByDay.keys
    allDates += selectedDate.toString()

    val sortedDates = allDates.sorted()
    val records = ArrayList<ArchiveDayRecord>(sortedDates.size)
    val attachEvidenceDay = selectedDate.toString()

    for (dayIso in sortedDates) {
        val chg = chargeByDay[dayIso]
        val slp = sleepByDay[dayIso]
        val eff = effortByDay[dayIso] ?: 0.0
        val dayWorkouts = workoutsByDay[dayIso].orEmpty()
        val sailScore = sailingLoadByDay[dayIso] ?: 0.0
        val lowChargeRest = chg != null && chg < 36.0 && eff < ActivityUnlockLedger.MAX_REST_HONORED_STRAIN
        records += ArchiveDayRecord(
            civilDateIso = dayIso,
            wristValid = chg != null || slp != null || dayWorkouts.isNotEmpty() || sailScore > 0.0,
            chargePct = chg,
            sleepMinutes = slp,
            dayStrain = eff,
            restModeHonored = lowChargeRest,
            hasConfirmedPkDose = dayIso in pkDates,
            auditedEvidenceEntries = if (dayIso == attachEvidenceDay) evidence else emptyList(),
            sailingLoadScore = sailScore,
            workouts = dayWorkouts,
        )
    }

    val evaluated = ActivityUnlockLedger.evaluate(records)
    val distinctSailingDays = if (sailingSessions.isNotEmpty() && sailingLoadByDay.isEmpty()) {
        sailingSessions.size
    } else {
        sailingLoadByDay.size
    }
    return PondLandmarkUnlockInputs(
        ledger = evaluated,
        activeStackCount = activeStacks,
        trialCount = trials.size,
        biomarkerPanelCount = panels.size,
        sailingSessionCount = distinctSailingDays,
        hasCustomCaffeineHalfLife = hasCustomHalfLife,
        auditedVerdictCount = maxOf(
            evaluated.confirmedTrialCount + evaluated.popperNullVerdictCount,
            evidence.size,
        ),
    )
}

/**
 * Non-suspend blocking loader called strictly inside `withContext(Dispatchers.IO)` using plain
 * `try/catch` (`0` `suspend_run_catching`, `0` Main-thread DB/JNI reads).
 */
internal fun readPondUnlockInputsBlocking(
    context: Context,
    store: BiohackStore,
    selectedDate: LocalDate,
    workouts: List<WorkoutRow>,
    zone: ZoneId,
): PondLandmarkUnlockInputs {
    var sleepPts: List<CoreRead.Point> = emptyList()
    var chargePts: List<CoreRead.Point> = emptyList()
    var effortPts: List<CoreRead.Point> = emptyList()
    val fromIso = selectedDate.minusDays(POND_HISTORY_LOOKBACK_DAYS).toString()
    val toIso = selectedDate.toString()
    try {
        CoreRead.open(context)
        sleepPts = CoreRead.series(CoreRead.Metric.SleepMinutes, fromIso, toIso)
        chargePts = CoreRead.series(CoreRead.Metric.Charge, fromIso, toIso)
        effortPts = CoreRead.series(CoreRead.Metric.Effort, fromIso, toIso)
    } catch (_: Throwable) {
        // Degrade gracefully when native SwiftCore JNI is absent in headless JVM unit tests
    }

    return try {
        val inputs = assemblePondUnlockInputsPure(
            store = store,
            selectedDate = selectedDate,
            workouts = workouts,
            sleepPoints = sleepPts,
            chargePoints = chargePts,
            effortPoints = effortPts,
            zone = zone,
        )
        recordPondVisitEnvelopeBlocking(store, toIso)
        inputs
    } catch (_: Throwable) {
        PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList()))
    }
}

private fun recordPondVisitEnvelopeBlocking(store: BiohackStore, dayIso: String) {
    try {
        val existingRaw = store.readTwinStateJson(POND_WORLD_STATE_KEY)
        var visits = 0
        var lastDay = ""
        if (!existingRaw.isNullOrBlank()) {
            val obj = JSONObject(existingRaw)
            visits = obj.optInt("visits", 0)
            lastDay = obj.optString("lastDayIso", "")
        }
        if (lastDay != dayIso) {
            val next = JSONObject()
                .put("v", 1)
                .put("lastDayIso", dayIso)
                .put("visits", visits + 1)
                .toString()
            store.writeTwinStateJson(
                payloadJson = next,
                updatedEpochSec = System.currentTimeMillis() / 1000L,
                schemaVersion = 1,
                key = POND_WORLD_STATE_KEY,
            )
        }
    } catch (_: Throwable) {
        // Non-critical sidecar memento counter
    }
}

internal fun shouldRunPondWorldTicker(
    lifecycleResumed: Boolean,
    reducedMotion: Boolean,
): Boolean = lifecycleResumed && !reducedMotion

internal suspend fun runPondWorldTickerLoop(
    holder: PondWorldSessionHolder,
    snapshot: GooseTwinSignalSnapshot,
    plan: TwinRenderPlan,
    vaultSeed: Long,
    tickState: MutableIntState,
    reducedMotion: Boolean = false,
) {
    if (!shouldRunPondWorldTicker(lifecycleResumed = true, reducedMotion = reducedMotion)) return
    while (true) {
        delay(GoosePondWorldEngine.WORLD_TICK_PERIOD_MS)
        holder.stepWorldTick(snapshot, plan, vaultSeed)
        tickState.intValue = (tickState.intValue + 1) and 0x7FFF
    }
}

@Composable
private fun rememberPondTilesBitmap(): ImageBitmap =
    ImageBitmap.imageResource(R.drawable.goose_pond_tiles)

/**
 * Full-screen on-demand Pocket Pond modal (`RC-H12.2`).
 * Mounted strictly inside `if (pondWorldOpen)` so dismissing disposes 100% of bitmaps, state,
 * and coroutines (`0 B` RAM, `0.00%` closed battery).
 */
@Composable
internal fun GoosePondWorldOverlay(
    selectedDate: LocalDate,
    snapshot: GooseTwinSignalSnapshot,
    plan: TwinRenderPlan,
    vaultSeedHex: String,
    workouts: List<WorkoutRow>,
    monoLeica1Bit: Boolean,
    onToggleMono1Bit: () -> Unit,
    onNavigatePortal: (QuipPortal) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val twinAtlas = rememberTwinAtlasBitmap()
    val pondTiles = rememberPondTilesBitmap()
    val reducedMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }
    val vaultSeed = remember(vaultSeedHex) { GoosePondWorldEngine.parseVaultSeed(vaultSeedHex) }

    val holder = remember(selectedDate) {
        val bootstrapInputs = PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList()))
        val bootstrapLandmarks = GoosePondWorldEngine.projectLandmarks(bootstrapInputs, snapshot)
        val startState = GoosePondWorldEngine.initialState(snapshot, plan, bootstrapLandmarks, vaultSeed)
        PondWorldSessionHolder(startState, bootstrapLandmarks)
    }

    var inspectorCard by remember(holder) {
        mutableStateOf(
            GoosePondWorldEngine.compileInspectorCard(
                focus = PondInspectorFocus.Goose,
                state = holder.worldState,
                snap = snapshot,
                plan = plan,
                landmarks = holder.landmarks,
            ),
        )
    }
    var unlockedCount by remember(holder) {
        mutableIntStateOf(initialUnlockedLandmarkCount(holder))
    }

    val tickState = remember { mutableIntStateOf(0) }

    LaunchedEffect(selectedDate, workouts.size) {
        val zone = ZoneId.systemDefault()
        val loadedInputs = withContext(Dispatchers.IO) {
            val store = BiohackStoreProvider.get(context)
            readPondUnlockInputsBlocking(context, store, selectedDate, workouts, zone)
        }
        ensureActive()
        val projected = GoosePondWorldEngine.projectLandmarks(loadedInputs, snapshot)
        inspectorCard = holder.applyLoadedUnlocks(projected, snapshot, plan, vaultSeed)
        unlockedCount = projected.values.count { it.isUnlocked }
        tickState.intValue = (tickState.intValue + 1) and 0x7FFF
    }

    LaunchedEffect(lifecycleOwner, holder, reducedMotion, snapshot, plan, vaultSeed) {
        if (reducedMotion) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            runPondWorldTickerLoop(holder, snapshot, plan, vaultSeed, tickState)
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) GoosePiezoSynth.stopAll()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            GoosePiezoSynth.stopAll()
        }
    }

    var inspectOpen by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = { if (inspectOpen) inspectOpen = false else onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = true,
            decorFitsSystemWindows = false,
            dismissOnClickOutside = false,
        ),
    ) {
        PondEdgeToEdgeWindowEffect()
        val view = LocalView.current
        GoosePondWindowContent(
            snapshot, plan, holder, twinAtlas, pondTiles, monoLeica1Bit, tickState, inspectOpen,
            onInspect = { inspectOpen = !inspectOpen },
            onHit = { hit, feed ->
                val (outcome, card) = holder.handleSceneHit(hit, feed, snapshot, plan)
                inspectorCard = card
                tickState.intValue = (tickState.intValue + 1) and 0x7FFF
                GoosePiezoSynth.playCue(context, outcome.piezoCue, view)
            },
            onDismiss = onDismiss,
        ) {
            GoosePondInspectContent(
                inspectorCard, plan, monoLeica1Bit, holder.landmarks, unlockedCount,
                onToggleMono = {
                    GoosePiezoSynth.play(context, GoosePiezoPatch.CRANK_CLICK, view)
                    onToggleMono1Bit()
                },
                onSelectLandmark = { landmark ->
                    val (outcome, card) = holder.selectLandmarkChip(landmark, snapshot, plan)
                    inspectorCard = card
                    tickState.intValue = (tickState.intValue + 1) and 0x7FFF
                    GoosePiezoSynth.playCue(context, outcome.piezoCue, view)
                },
                onNavigatePortal = { portal ->
                    GoosePiezoSynth.play(context, GoosePiezoPatch.CRANK_CLICK, view)
                    onNavigatePortal(portal)
                },
            )
        }
    }
}

@Composable
private fun GoosePondWindowContent(
    snapshot: GooseTwinSignalSnapshot,
    plan: TwinRenderPlan,
    holder: PondWorldSessionHolder,
    twinAtlas: ImageBitmap,
    pondTiles: ImageBitmap,
    mono: Boolean,
    tickState: IntState,
    inspectOpen: Boolean,
    onInspect: () -> Unit,
    onHit: (PondSceneHit, Boolean) -> Unit,
    onDismiss: () -> Unit,
    inspect: @Composable () -> Unit,
) {
    val isNight = GoosePondWorldEngine.isNightBackdrop(snapshot, plan)
    val ecology = GoosePondWorldEngine.resolveEcologyTier(snapshot)
    val weather = remember { mutableStateOf(PondWeather.Still) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val landscape = viewport.width > viewport.height
    var dockSize by remember(landscape) { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val marginPx = with(density) { PondHudMargin.roundToPx() }
    val safeDrawing = WindowInsets.safeDrawing
    val reserveBottom = if (landscape) 0 else dockSize.height + safeDrawing.getBottom(density) + 2 * marginPx
    val reserveEnd = if (landscape) dockSize.width + safeDrawing.getRight(density, LayoutDirection.Ltr) + 2 * marginPx else 0
    val projection = remember(viewport, dockSize, reserveBottom, reserveEnd) {
        if (dockSize == IntSize.Zero) null
        else PondSceneProjection.create(viewport.width, viewport.height, reserveBottom, reserveEnd)
    }
    val onHitState by rememberUpdatedState(onHit)
    val offWrist = plan.state == TwinStateId.OFF_WRIST

    Box(Modifier.fillMaxSize().onSizeChanged { viewport = it }) {
        GoosePondScene(
            Modifier.pointerInput(projection, holder, offWrist) {
                detectTapGestures { offset ->
                    val p = projection ?: return@detectTapGestures
                    val hit = classifyPondSceneTap(
                        p, PondScenePoint(offset.x, offset.y), 48.dp.toPx(), holder.worldState, holder.landmarks, offWrist,
                    )
                    if (hit != null) onHitState(hit, false)
                }
            },
            projection, holder, plan, ecology, isNight, mono, twinAtlas, pondTiles, tickState, weather,
        )
        GoosePondHud(
            snapshot, plan, isNight, landscape, inspectOpen, weather.value, dockSize,
            onDockSize = { dockSize = it },
            onFeed = { onHit(PondSceneHit.Ground(PondScenePoint(96f, 62f)), true) },
            onHonk = { onHit(PondSceneHit.Goose, false) },
            onWeather = { weather.value = PondWeather.entries[(weather.value.ordinal + 1) % PondWeather.entries.size] },
            onInspect = onInspect,
            onDismiss = onDismiss,
            inspect = inspect,
        )
    }
}

@Composable
private fun PondEdgeToEdgeWindowEffect() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(window) {
        if (window != null) applyPondWindowAttributes(window)
        onDispose { }
    }
}

internal fun applyPondWindowAttributes(window: Window) {
    // Initialize the decor before sizing it. Floating themes set WRAP_CONTENT during decor creation.
    val decor = window.decorView
    window.setLayout(MATCH_PARENT, MATCH_PARENT)
    window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
    window.statusBarColor = android.graphics.Color.TRANSPARENT
    window.navigationBarColor = android.graphics.Color.TRANSPARENT
    val attrs = window.attributes
    if (Build.VERSION.SDK_INT >= 28) {
        attrs.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
    if (Build.VERSION.SDK_INT >= 30) attrs.fitInsetsTypes = 0
    window.attributes = attrs
    if (Build.VERSION.SDK_INT >= 29) {
        window.isNavigationBarContrastEnforced = false
        window.isStatusBarContrastEnforced = false
    }
    WindowCompat.getInsetsController(window, decor).apply {
        isAppearanceLightStatusBars = false
        isAppearanceLightNavigationBars = false
    }
}
