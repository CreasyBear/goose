package com.noop.ui.today

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.R
import com.noop.biohack.loadTwinState
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkUnlockInputs
import com.noop.biohack.twin.PondSceneProjection
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.data.GooseStoreGateway
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.presenter.TodayUiModel
import com.noop.ui.recovery.GooseRestMode
import com.noop.ui.twin.GoosePondScene
import com.noop.ui.twin.PondWeather
import com.noop.ui.twin.PondWorldSessionHolder
import com.noop.ui.twin.TwinMachineHolder
import com.noop.ui.twin.assembleGooseTwinSignalSnapshot
import com.noop.ui.twin.readPondUnlockInputsBlocking
import com.noop.ui.twin.rememberTwinAtlasBitmap
import com.noop.ui.twin.resolveTwinInSleepWindow
import com.noop.ui.twin.runPondWorldTickerLoop
import java.time.Instant

/** How the goose is on the day of the page: what the Pond band draws, and what the goose says. The twin's own rules decide it. */
@Immutable
internal class TodayTwin(val signal: GooseTwinSignalSnapshot, val plan: TwinRenderPlan, val vaultSeedHex: String) {
    val isNight: Boolean get() = GoosePondWorldEngine.isNightBackdrop(signal, plan)
}

@Composable
internal fun rememberTodayTwin(viewModel: AppViewModel, model: TodayUiModel): TodayTwin {
    val context = LocalContext.current
    val activeWorkout by viewModel.activeWorkout.collectAsStateWithLifecycle()
    var persisted by remember { mutableStateOf(GooseTwinPersistedState()) }
    LaunchedEffect(model.selectedDate, model.snapshot?.todayCore) {
        GooseStoreGateway.withBiohackStore(context, "the pond") { it.loadTwinState() }.orNull()?.let { persisted = it }
    }
    val rests = remember(context, model.isToday, model.selectedDate, model.nowEpochSec) {
        model.isToday && GooseRestMode(NoopPrefs.of(context)).read()?.active(model.nowEpochSec * 1_000L) == true
    }
    val sleeps = remember(model.snapshot?.circadian36h, model.nowEpochSec, model.isToday) {
        model.isToday && resolveTwinInSleepWindow(model.snapshot?.circadian36h, model.nowEpochSec)
    }
    val time = Instant.ofEpochSecond(model.nowEpochSec).atZone(model.zone).toLocalTime()
    val machine = remember(model.selectedDate) { TwinMachineHolder() }
    return remember(model.snapshot, model.day, model.recoveryState, model.dayWorkouts, model.nowEpochSec, activeWorkout, persisted, rests, sleeps) {
        val signal = assembleGooseTwinSignalSnapshot(
            selectedDate = model.selectedDate, matchedSnapshot = model.snapshot, day = model.day, recoveryState = model.recoveryState,
            dayWorkouts = model.dayWorkouts, liveBpm = null,
            activeWorkoutSportName = activeWorkout?.sport?.name?.takeIf { model.isToday },
            activeWorkoutZone = activeWorkout?.targetZone?.takeIf { model.isToday },
            restModeActive = rests, persisted = persisted, activeTrial = null, latestFalsifiedTrialId = null, hasUnseenCoachCue = false,
            // The core's own level now, so the goose and the page speak of one number.
            caffeineActiveNowMg = model.snapshot?.todayCore?.core?.caffeineActiveNowMg?.takeIf { model.isToday } ?: 0.0,
            plannedBedtimeMinutes = NoopPrefs.caffeineBedtimeMinutes(context), habitualMidsleepMinutes = NoopPrefs.habitualMidsleepMinutes(context),
            z4ThresholdBpm = null, honkTapImpulseId = 0L, monotonicElapsedMs = SystemClock.elapsedRealtime(), wallEpochSec = model.nowEpochSec,
            localMinuteOfDay = time.hour * 60 + time.minute, inSleepWindow = sleeps, calibrationStage = model.snapshot?.calibrationStatus?.stage,
        )
        TodayTwin(signal, machine.advance(signal).plan, persisted.vaultSeedHex)
    }
}

/**
 * Where the goose stands in the scene, from 0 to 1 both ways. The scene says it with the projection it is drawn with, and the band asks
 * while it places the scene, so following the goose draws nothing again.
 */
@Stable
internal class TodayPondFocus {
    var asked by mutableStateOf<() -> Offset>({ Rest })
        internal set

    fun share(): Offset = asked()

    companion object {
        /** Before there is a world. */
        val Rest = Offset(0.5f, 0.6f)
    }
}

/**
 * The live Pond at the size of its room, so its pixels stay whole. It is stepped here only while [alive]: the band says when it can be
 * seen, and the page says when the full Pond is open.
 */
@Composable
internal fun TodayPondScene(viewModel: AppViewModel, model: TodayUiModel, twin: TodayTwin, alive: Boolean, near: TodayPondFocus) {
    val context = LocalContext.current
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val seed = remember(twin.vaultSeedHex) { GoosePondWorldEngine.parseVaultSeed(twin.vaultSeedHex) }
    val holder = remember(model.selectedDate) {
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList())), twin.signal,
        )
        PondWorldSessionHolder(GoosePondWorldEngine.initialState(twin.signal, twin.plan, landmarks, seed), landmarks)
    }
    val tick = remember { mutableIntStateOf(0) }
    LaunchedEffect(holder, workouts.size) {
        val inputs = GooseStoreGateway.withBiohackStore(context, "the pond") { store ->
            readPondUnlockInputsBlocking(context, store, model.selectedDate, workouts, model.zone)
        }.orNull() ?: return@LaunchedEffect
        holder.applyLoadedUnlocks(GoosePondWorldEngine.projectLandmarks(inputs, twin.signal), twin.signal, twin.plan, seed)
        tick.intValue = (tick.intValue + 1) and 0x7FFF
    }
    LaunchedEffect(alive, holder, twin, seed) {
        if (alive) runPondWorldTickerLoop(holder, twin.signal, twin.plan, seed, tick)
    }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val projection = remember(size) { if (size == IntSize.Zero) null else PondSceneProjection.create(size.width, size.height) }
    LaunchedEffect(near, holder, projection, size) {
        near.asked = {
            // The world is no state of Compose. The tick says that it moved.
            tick.intValue
            projection?.project(holder.worldState.gooseX, holder.worldState.gooseY)?.let { Offset(it.x / size.width, it.y / size.height) } ?: TodayPondFocus.Rest
        }
    }
    Box(Modifier.fillMaxSize().onSizeChanged { size = it }) {
        GoosePondScene(
            modifier = Modifier.fillMaxSize(), projection = projection, holder = holder, plan = twin.plan,
            ecology = GoosePondWorldEngine.resolveEcologyTier(twin.signal), isNight = twin.isNight,
            mono = remember(context) { NoopPrefs.gooseTwinMono1Bit(context) }, twinAtlas = rememberTwinAtlasBitmap(),
            pondTiles = ImageBitmap.imageResource(R.drawable.goose_pond_tiles), tick = tick,
            weather = remember { mutableStateOf(PondWeather.Still) },
            bioluminescentColor = Color.Unspecified,
            hoveredLandmark = remember { mutableStateOf<PondLandmarkId?>(null) },
        )
    }
}
