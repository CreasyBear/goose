package com.noop.ui.twin

import com.noop.domain.GooseSessionClocks

import com.noop.biohack.format.GooseStrapState
import com.noop.data.CorePoint
import com.noop.data.GooseStoreGateway

import android.content.Context
import com.noop.NoopApplication
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.components.GooseChip
import com.noop.ui.designsystem.components.LocalGooseSampleData
import com.noop.ui.today.GooseSampleSandbox
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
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
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.ArchiveDayRecord
import com.noop.biohack.twin.ArchiveWorkoutInput
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.PondBehaviorMode
import com.noop.biohack.twin.PondInspectorCard
import com.noop.biohack.twin.PondInspectorFocus
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkStatus
import com.noop.biohack.twin.PondLandmarkUnlockInputs
import com.noop.biohack.twin.PondSceneHit
import com.noop.biohack.twin.PondScenePoint
import com.noop.biohack.twin.PondSceneProjection
import com.noop.biohack.twin.PondTapOutcome
import com.noop.biohack.twin.PondTapTargetKind
import com.noop.biohack.twin.PondWorldState
import com.noop.biohack.twin.QuipPortal
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinStateId
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.GooseBatterySaverCadence
import com.noop.ui.designsystem.rememberBatterySaverOn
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.json.JSONObject

internal const val POND_WORLD_STATE_KEY: String = "pond_world_v1"
private const val POND_HISTORY_LOOKBACK_DAYS: Long = 90L
internal const val POND_WAKE_CAPACITY: Int = 14
internal const val POND_WAKE_MAX_AGE_TICKS: Int = 10
internal const val POND_DRAG_WAKE_CAPACITY: Int = 20
internal const val POND_DRAG_WAKE_MAX_AGE_TICKS: Int = 14
internal const val POND_RIPPLE_CAPACITY: Int = 8
internal const val POND_PARTICLE_CAPACITY: Int = 24
internal const val POND_FEED_CRUMB_COUNT: Int = 3
private val FEED_CRUMB_ORIGIN_X = floatArrayOf(96f, 89f, 103f)
private val FEED_CRUMB_ORIGIN_Y = floatArrayOf(106f, 107f, 107f)
internal val FEED_CRUMB_TARGET_X = floatArrayOf(96f, 83f, 109f)
internal val FEED_CRUMB_TARGET_Y = floatArrayOf(62f, 66f, 65f)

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
    val showFeedCrumbs: Boolean
        get() = feedCrumbs && (worldState.tapRippleTicksLeft > 0 || hasActiveFeedCrumbs())
    var focus: PondInspectorFocus = PondInspectorFocus.Goose
        private set

    internal val wakeCapacity: Int = POND_WAKE_CAPACITY
    internal val wakeX = FloatArray(POND_WAKE_CAPACITY)
    internal val wakeY = FloatArray(POND_WAKE_CAPACITY)
    internal val wakeHeading = FloatArray(POND_WAKE_CAPACITY)
    internal val wakeAgeTicks = IntArray(POND_WAKE_CAPACITY) { -1 }
    private var wakeHead: Int = 0

    internal val dragWakeCapacity: Int = POND_DRAG_WAKE_CAPACITY
    internal val dragWakeX = FloatArray(POND_DRAG_WAKE_CAPACITY)
    internal val dragWakeY = FloatArray(POND_DRAG_WAKE_CAPACITY)
    internal val dragWakeAgeTicks = IntArray(POND_DRAG_WAKE_CAPACITY) { -1 }
    internal val dragWakeSeq = IntArray(POND_DRAG_WAKE_CAPACITY)
    private var dragWakeHead: Int = 0
    private var nextDragSeq: Int = 1

    internal val rippleCapacity: Int = POND_RIPPLE_CAPACITY
    internal val rippleX = FloatArray(POND_RIPPLE_CAPACITY)
    internal val rippleY = FloatArray(POND_RIPPLE_CAPACITY)
    internal val rippleTicksLeft = IntArray(POND_RIPPLE_CAPACITY)
    internal val rippleMaxTicks = IntArray(POND_RIPPLE_CAPACITY)
    private var rippleHead: Int = 0

    internal val particleCapacity: Int = POND_PARTICLE_CAPACITY
    internal val particleX = FloatArray(POND_PARTICLE_CAPACITY)
    internal val particleY = FloatArray(POND_PARTICLE_CAPACITY)
    internal val particleVx = FloatArray(POND_PARTICLE_CAPACITY)
    internal val particleVy = FloatArray(POND_PARTICLE_CAPACITY)
    internal val particleTicksLeft = IntArray(POND_PARTICLE_CAPACITY)
    internal val particleMaxTicks = IntArray(POND_PARTICLE_CAPACITY)
    internal val particleKind = IntArray(POND_PARTICLE_CAPACITY)
    private var particleHead: Int = 0

    internal val crumbX = FloatArray(POND_FEED_CRUMB_COUNT)
    internal val crumbY = FloatArray(POND_FEED_CRUMB_COUNT)
    internal val crumbArcHeight = FloatArray(POND_FEED_CRUMB_COUNT)
    internal val crumbState = IntArray(POND_FEED_CRUMB_COUNT)
    private val crumbFlightTicks = IntArray(POND_FEED_CRUMB_COUNT)
    internal var feedTargetCrumb: Int = -1
    private var feedPeckPauseTicks: Int = 0
    internal val peckOrderLog = IntArray(POND_FEED_CRUMB_COUNT) { -1 }
    internal var peckOrderCount: Int = 0
        private set

    internal var swimHeadingRad: Float = 0f
    internal var curveActive: Boolean = false
    private var curveStartX: Float = 0f
    private var curveStartY: Float = 0f
    private var curveCtrlX: Float = 0f
    private var curveCtrlY: Float = 0f
    private var curveEndX: Float = 0f
    private var curveEndY: Float = 0f
    private var curveProgress: Float = 0f
    private var curveStepDelta: Float = 0.1f
    private var curveSign: Int = 1

    fun dragWakeHeadIndex(): Int = dragWakeHead

    fun activeWakeCount(): Int = wakeAgeTicks.count { it >= 0 }

    fun activeDragWakeCount(): Int = dragWakeAgeTicks.count { it >= 0 }

    fun activeRippleCount(): Int = rippleTicksLeft.count { it > 0 }

    fun activeParticleCount(kindFilter: Int = -1): Int {
        var count = 0
        for (i in 0 until particleCapacity) {
            if (particleTicksLeft[i] > 0 && (kindFilter < 0 || particleKind[i] == kindFilter)) {
                count++
            }
        }
        return count
    }

    private fun hasActiveFeedCrumbs(): Boolean {
        for (i in 0 until POND_FEED_CRUMB_COUNT) {
            if (crumbState[i] > 0) return true
        }
        return false
    }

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
        val prevX = worldState.gooseX
        val prevY = worldState.gooseY
        stepEffectsOneTick()
        stepArcingFeedCrumbs()

        if (plan.state != TwinStateId.OFF_WRIST && feedTargetCrumb in 0 until POND_FEED_CRUMB_COUNT) {
            if (feedPeckPauseTicks > 0) {
                val stepped = GoosePondWorldEngine.step(
                    worldState.copy(
                        mode = PondBehaviorMode.PERCH_IDLE,
                        modeTicksRemaining = 4,
                        activeLoop = CoreLoopId.POST_MEAL_PECK_GULP,
                    ),
                    snap,
                    plan,
                    landmarks,
                    vaultSeed,
                )
                worldState = stepped.copy(
                    gooseX = worldState.gooseX,
                    gooseY = worldState.gooseY,
                    activeLoop = CoreLoopId.POST_MEAL_PECK_GULP,
                )
                feedPeckPauseTicks--
                if (feedPeckPauseTicks == 0) {
                    advanceToNextFeedCrumb(plan)
                }
                recordSwimWakeIfMoved(prevX, prevY)
                return
            }
        }

        stepWorldMovement(snap, plan, vaultSeed)

        if (plan.state != TwinStateId.OFF_WRIST && feedTargetCrumb in 0 until POND_FEED_CRUMB_COUNT) {
            checkAndPeckActiveCrumb()
        }
        recordSwimWakeIfMoved(prevX, prevY)
    }

    private fun stepWorldMovement(
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        vaultSeed: Long,
    ) {
        val pierUnlocked = landmarks[PondLandmarkId.SAILING_PIER]?.isUnlocked == true
        if (curveActive && worldState.mode == PondBehaviorMode.STEER_TO_TAP && plan.state != TwinStateId.OFF_WRIST) {
            val nextT = (curveProgress + curveStepDelta).coerceAtMost(1f)
            if (nextT < 1f) {
                val inv = 1f - nextT
                val bx = (inv * inv * curveStartX + 2f * inv * nextT * curveCtrlX + nextT * nextT * curveEndX)
                    .coerceIn(12f, 180f)
                val by = (inv * inv * curveStartY + 2f * inv * nextT * curveCtrlY + nextT * nextT * curveEndY)
                    .coerceIn(GoosePondWorldEngine.SHORE_TOP_Y, 112f)
                val tx = bx - worldState.gooseX
                val ty = by - worldState.gooseY
                if (hypot(tx, ty) > 0.05f) {
                    swimHeadingRad = lerpAngleRad(swimHeadingRad, atan2(ty, tx), 0.55f)
                }
                val stepped = GoosePondWorldEngine.step(worldState, snap, plan, landmarks, vaultSeed)
                val nextSwim = GoosePondWorldEngine.isGooseSwimmingAt(bx, by, pierUnlocked)
                val facing = if (cos(swimHeadingRad) >= 0f) 1 else -1
                worldState = stepped.copy(
                    gooseX = bx,
                    gooseY = by,
                    targetX = curveEndX,
                    targetY = curveEndY,
                    facingDir = facing,
                    mode = PondBehaviorMode.STEER_TO_TAP,
                    isSwimming = nextSwim,
                    activeLoop = if (nextSwim) CoreLoopId.WADDLE else stepped.activeLoop,
                )
                curveProgress = nextT
                return
            }
            curveActive = false
            curveProgress = 1f
            worldState = GoosePondWorldEngine.step(
                worldState.copy(
                    gooseX = curveEndX,
                    gooseY = curveEndY,
                    targetX = curveEndX,
                    targetY = curveEndY,
                ),
                snap,
                plan,
                landmarks,
                vaultSeed,
            )
            return
        }
        curveActive = false
        worldState = GoosePondWorldEngine.step(worldState, snap, plan, landmarks, vaultSeed)
    }

    private fun stepEffectsOneTick() {
        for (i in 0 until wakeCapacity) {
            val age = wakeAgeTicks[i]
            if (age >= 0) {
                wakeAgeTicks[i] = if (age + 1 > POND_WAKE_MAX_AGE_TICKS) -1 else age + 1
            }
        }
        for (i in 0 until dragWakeCapacity) {
            val age = dragWakeAgeTicks[i]
            if (age >= 0) {
                dragWakeAgeTicks[i] = if (age + 1 > POND_DRAG_WAKE_MAX_AGE_TICKS) -1 else age + 1
            }
        }
        for (i in 0 until rippleCapacity) {
            if (rippleTicksLeft[i] > 0) rippleTicksLeft[i]--
        }
        for (i in 0 until particleCapacity) {
            val left = particleTicksLeft[i]
            if (left <= 0) continue
            particleX[i] = (particleX[i] + particleVx[i]).coerceIn(6f, 186f)
            particleY[i] = (particleY[i] + particleVy[i]).coerceIn(22f, 116f)
            when (particleKind[i]) {
                1 -> {
                    particleVy[i] += 0.35f
                    particleVx[i] *= 0.90f
                }
                0 -> {
                    particleVy[i] += 0.05f
                    particleVx[i] *= 0.86f
                }
                else -> {
                    particleVx[i] *= 0.88f
                    particleVy[i] *= 0.88f
                }
            }
            particleTicksLeft[i] = left - 1
        }
    }

    private fun stepArcingFeedCrumbs() {
        for (i in 0 until POND_FEED_CRUMB_COUNT) {
            if (crumbState[i] != 1) continue
            val rem = crumbFlightTicks[i] - 1
            crumbFlightTicks[i] = rem.coerceAtLeast(0)
            if (rem <= 0) {
                markCrumbLanded(i)
            } else {
                crumbX[i] = (FEED_CRUMB_ORIGIN_X[i] + FEED_CRUMB_TARGET_X[i]) * 0.5f
                crumbY[i] = (FEED_CRUMB_ORIGIN_Y[i] + FEED_CRUMB_TARGET_Y[i]) * 0.5f
                crumbArcHeight[i] = 14f
            }
        }
    }

    private fun checkAndPeckActiveCrumb() {
        val idx = feedTargetCrumb
        if (idx !in 0 until POND_FEED_CRUMB_COUNT || crumbState[idx] == 0) return
        val tx = FEED_CRUMB_TARGET_X[idx]
        val ty = FEED_CRUMB_TARGET_Y[idx]
        val dist = hypot(worldState.gooseX - tx, worldState.gooseY - ty)
        val stoppedEarly = !curveActive && worldState.mode != PondBehaviorMode.STEER_TO_TAP && dist <= 3.5f
        if (dist <= 2.4f || stoppedEarly) {
            if (crumbState[idx] == 1) markCrumbLanded(idx)
            crumbState[idx] = 0
            if (peckOrderCount < POND_FEED_CRUMB_COUNT) {
                peckOrderLog[peckOrderCount++] = idx
            }
            spawnPeckSplash(tx, ty)
            curveActive = false
            feedPeckPauseTicks = 1
            worldState = worldState.copy(
                gooseX = tx,
                gooseY = ty,
                targetX = tx,
                targetY = ty,
                activeLoop = CoreLoopId.POST_MEAL_PECK_GULP,
                isSwimming = GoosePondWorldEngine.isGooseSwimmingAt(
                    tx,
                    ty,
                    landmarks[PondLandmarkId.SAILING_PIER]?.isUnlocked == true,
                ),
                tapRippleX = tx,
                tapRippleY = ty,
                tapRippleTicksLeft = GoosePondWorldEngine.TAP_RIPPLE_TICKS,
            )
        }
    }

    private fun advanceToNextFeedCrumb(plan: TwinRenderPlan) {
        var next = feedTargetCrumb + 1
        while (next < POND_FEED_CRUMB_COUNT && crumbState[next] == 0) {
            next++
        }
        if (next >= POND_FEED_CRUMB_COUNT) {
            feedTargetCrumb = -1
            feedCrumbs = false
            return
        }
        feedTargetCrumb = next
        val tx = FEED_CRUMB_TARGET_X[next]
        val ty = FEED_CRUMB_TARGET_Y[next]
        val dx = tx - worldState.gooseX
        worldState = worldState.copy(
            targetX = tx,
            targetY = ty,
            facingDir = if (abs(dx) > 0.25f) (if (dx >= 0f) 1 else -1) else worldState.facingDir,
            mode = PondBehaviorMode.STEER_TO_TAP,
            activeLoop = if (worldState.isSwimming) CoreLoopId.WADDLE else plan.loop,
        )
        startCurvedTrajectory(
            startX = worldState.gooseX,
            startY = worldState.gooseY,
            endX = tx,
            endY = ty,
            isWaterTarget = true,
            isSprinting = false,
        )
    }

    private fun recordSwimWakeIfMoved(prevX: Float, prevY: Float) {
        val dx = worldState.gooseX - prevX
        val dy = worldState.gooseY - prevY
        if (hypot(dx, dy) >= 0.35f && worldState.isSwimming) {
            if (!curveActive) {
                swimHeadingRad = atan2(dy, dx)
            }
            wakeX[wakeHead] = worldState.gooseX
            wakeY[wakeHead] = worldState.gooseY
            wakeHeading[wakeHead] = swimHeadingRad
            wakeAgeTicks[wakeHead] = 0
            wakeHead = (wakeHead + 1) % wakeCapacity
        }
    }

    fun markCrumbLanded(index: Int) {
        if (index !in 0 until POND_FEED_CRUMB_COUNT) return
        if (crumbState[index] != 1) return
        crumbState[index] = 2
        crumbX[index] = FEED_CRUMB_TARGET_X[index]
        crumbY[index] = FEED_CRUMB_TARGET_Y[index]
        crumbArcHeight[index] = 0f
        crumbFlightTicks[index] = 0
        spawnRipple(crumbX[index], crumbY[index], GoosePondWorldEngine.TAP_RIPPLE_TICKS)
        spawnDroplets(crumbX[index], crumbY[index], count = 2)
    }

    fun recordDragWakePoint(
        worldX: Float,
        worldY: Float,
        plan: TwinRenderPlan,
    ) {
        if (!worldX.isFinite() || !worldY.isFinite()) return
        if (GoosePondWorldEngine.pondSignedDepth(worldX, worldY) <= 0f) return
        cancelFeedSequence()
        val wx = worldX.coerceIn(12f, 180f)
        val wy = worldY.coerceIn(GoosePondWorldEngine.SHORE_TOP_Y, 112f)
        dragWakeX[dragWakeHead] = wx
        dragWakeY[dragWakeHead] = wy
        dragWakeAgeTicks[dragWakeHead] = 0
        dragWakeSeq[dragWakeHead] = nextDragSeq++
        dragWakeHead = (dragWakeHead + 1) % dragWakeCapacity
        spawnRipple(wx, wy, maxTicks = 5)
        if (plan.state != TwinStateId.OFF_WRIST) {
            val dx = wx - worldState.gooseX
            val dy = wy - worldState.gooseY
            if (hypot(dx, dy) > 0.25f) {
                swimHeadingRad = lerpAngleRad(swimHeadingRad, atan2(dy, dx), 0.65f)
            }
            curveActive = false
            worldState = worldState.copy(
                targetX = wx,
                targetY = wy,
                facingDir = if (abs(dx) > 0.25f) (if (dx >= 0f) 1 else -1) else worldState.facingDir,
                mode = PondBehaviorMode.STEER_TO_TAP,
                activeLoop = CoreLoopId.WADDLE,
            )
            focus = PondInspectorFocus.Goose
        }
    }

    fun handleSceneHit(
        hit: PondSceneHit,
        feed: Boolean,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
    ): Pair<PondTapOutcome, PondInspectorCard> {
        val prevX = worldState.gooseX
        val prevY = worldState.gooseY
        val outcome = when (hit) {
            PondSceneHit.Goose -> GoosePondWorldEngine.tapGoose(worldState, plan)
            PondSceneHit.Cameo -> GoosePondWorldEngine.tapCameo(worldState)
            is PondSceneHit.Landmark -> GoosePondWorldEngine.tapLandmark(worldState, hit.id, snap, plan, landmarks)
            is PondSceneHit.Ground -> GoosePondWorldEngine.tapOpenGround(
                worldState, hit.point.x, hit.point.y, snap, plan, landmarks,
            )
        }
        val pair = applyOutcome(outcome, snap, plan)
        if (hit is PondSceneHit.Ground && feed) {
            triggerThreeCrumbFeed(plan)
            return pair.first to GoosePondWorldEngine.compileInspectorCard(focus, worldState, snap, plan, landmarks)
        }
        cancelFeedSequence()
        when (hit) {
            PondSceneHit.Goose -> {
                curveActive = false
                if (plan.state != TwinStateId.OFF_WRIST) {
                    spawnGooseTapBurst(worldState.gooseX, worldState.gooseY, worldState.isSwimming)
                }
            }
            is PondSceneHit.Landmark -> {
                curveActive = false
                val slot = landmarks[hit.id]?.slot ?: hit.id.defaultSlot
                spawnLandmarkReaction(slot.anchorX.toFloat(), slot.anchorY.toFloat())
            }
            PondSceneHit.Cameo -> curveActive = false
            is PondSceneHit.Ground -> {
                val isWater = GoosePondWorldEngine.pondSignedDepth(hit.point.x, hit.point.y) > 0f
                if (isWater && plan.state != TwinStateId.OFF_WRIST) {
                    spawnRipple(outcome.state.targetX, outcome.state.targetY, GoosePondWorldEngine.TAP_RIPPLE_TICKS)
                    startCurvedTrajectory(
                        startX = prevX,
                        startY = prevY,
                        endX = outcome.state.targetX,
                        endY = outcome.state.targetY,
                        isWaterTarget = true,
                        isSprinting = outcome.state.activeLoop == CoreLoopId.Z4_Z5_SPRINT,
                    )
                } else {
                    curveActive = false
                }
            }
        }
        return pair
    }

    fun handleWorldTap(
        worldX: Float,
        worldY: Float,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
    ): Pair<PondTapOutcome, PondInspectorCard> {
        cancelFeedSequence()
        val prevX = worldState.gooseX
        val prevY = worldState.gooseY
        val outcome = GoosePondWorldEngine.onTap(worldState, worldX, worldY, snap, plan, landmarks)
        val pair = applyOutcome(outcome, snap, plan)
        when (outcome.targetKind) {
            PondTapTargetKind.GOOSE_HONK -> {
                curveActive = false
                if (plan.state != TwinStateId.OFF_WRIST) {
                    spawnGooseTapBurst(worldState.gooseX, worldState.gooseY, worldState.isSwimming)
                }
            }
            PondTapTargetKind.LANDMARK_SELECT -> {
                curveActive = false
                val lm = (outcome.focus as? PondInspectorFocus.Landmark)?.id
                if (lm != null) {
                    val slot = landmarks[lm]?.slot ?: lm.defaultSlot
                    spawnLandmarkReaction(slot.anchorX.toFloat(), slot.anchorY.toFloat())
                }
            }
            PondTapTargetKind.OPEN_WATER_OR_SHORE -> {
                val isWater = worldX.isFinite() && worldY.isFinite() &&
                    GoosePondWorldEngine.pondSignedDepth(worldX, worldY) > 0f
                if (isWater && plan.state != TwinStateId.OFF_WRIST) {
                    spawnRipple(outcome.state.targetX, outcome.state.targetY, GoosePondWorldEngine.TAP_RIPPLE_TICKS)
                    startCurvedTrajectory(
                        startX = prevX,
                        startY = prevY,
                        endX = outcome.state.targetX,
                        endY = outcome.state.targetY,
                        isWaterTarget = true,
                        isSprinting = outcome.state.activeLoop == CoreLoopId.Z4_Z5_SPRINT,
                    )
                } else {
                    curveActive = false
                }
            }
            PondTapTargetKind.CAMEO_SELECT -> curveActive = false
        }
        return pair
    }

    fun selectLandmarkChip(
        landmarkId: PondLandmarkId,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
    ): Pair<PondTapOutcome, PondInspectorCard> {
        cancelFeedSequence()
        curveActive = false
        val outcome = GoosePondWorldEngine.selectLandmark(worldState, landmarkId, snap, plan, landmarks)
        val slot = landmarks[landmarkId]?.slot ?: landmarkId.defaultSlot
        spawnLandmarkReaction(slot.anchorX.toFloat(), slot.anchorY.toFloat())
        return applyOutcome(outcome, snap, plan)
    }

    private fun triggerThreeCrumbFeed(plan: TwinRenderPlan) {
        feedCrumbs = true
        peckOrderCount = 0
        for (i in 0 until POND_FEED_CRUMB_COUNT) peckOrderLog[i] = -1
        if (plan.state == TwinStateId.OFF_WRIST) {
            feedTargetCrumb = -1
            return
        }
        crumbState[0] = 2
        crumbX[0] = FEED_CRUMB_TARGET_X[0]
        crumbY[0] = FEED_CRUMB_TARGET_Y[0]
        crumbArcHeight[0] = 0f
        crumbFlightTicks[0] = 0
        spawnRipple(crumbX[0], crumbY[0], GoosePondWorldEngine.TAP_RIPPLE_TICKS)

        for (i in 1 until POND_FEED_CRUMB_COUNT) {
            crumbState[i] = 1
            crumbX[i] = FEED_CRUMB_ORIGIN_X[i]
            crumbY[i] = FEED_CRUMB_ORIGIN_Y[i]
            crumbArcHeight[i] = 10f
            crumbFlightTicks[i] = i
        }
        feedTargetCrumb = 0
        feedPeckPauseTicks = 0
        startCurvedTrajectory(
            startX = worldState.gooseX,
            startY = worldState.gooseY,
            endX = FEED_CRUMB_TARGET_X[0],
            endY = FEED_CRUMB_TARGET_Y[0],
            isWaterTarget = true,
            isSprinting = false,
        )
    }

    private fun cancelFeedSequence() {
        feedCrumbs = false
        feedTargetCrumb = -1
        feedPeckPauseTicks = 0
        for (i in 0 until POND_FEED_CRUMB_COUNT) {
            crumbState[i] = 0
            crumbArcHeight[i] = 0f
            crumbFlightTicks[i] = 0
        }
    }

    private fun startCurvedTrajectory(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        isWaterTarget: Boolean,
        isSprinting: Boolean,
    ) {
        val dx = endX - startX
        val dy = endY - startY
        val dist = hypot(dx, dy)
        if (!isWaterTarget || dist < 6f) {
            curveActive = false
            if (dist > 0.25f) swimHeadingRad = atan2(dy, dx)
            return
        }
        curveSign = -curveSign
        val nx = -dy / dist
        val ny = dx / dist
        val midX = (startX + endX) * 0.5f
        val midY = (startY + endY) * 0.5f
        var bow = (dist * 0.28f).coerceIn(4f, 16f)
        var cx = (midX + nx * bow * curveSign).coerceIn(16f, 176f)
        var cy = (midY + ny * bow * curveSign).coerceIn(GoosePondWorldEngine.SHORE_TOP_Y, 108f)
        if (GoosePondWorldEngine.pondSignedDepth(cx, cy) <= 0.02f) {
            val altX = (midX - nx * bow * curveSign).coerceIn(16f, 176f)
            val altY = (midY - ny * bow * curveSign).coerceIn(GoosePondWorldEngine.SHORE_TOP_Y, 108f)
            if (GoosePondWorldEngine.pondSignedDepth(altX, altY) > 0.02f) {
                cx = altX
                cy = altY
            } else {
                bow *= 0.45f
                cx = (midX + nx * bow * curveSign).coerceIn(16f, 176f)
                cy = (midY + ny * bow * curveSign).coerceIn(GoosePondWorldEngine.SHORE_TOP_Y, 108f)
            }
        }
        curveStartX = startX
        curveStartY = startY
        curveCtrlX = cx
        curveCtrlY = cy
        curveEndX = endX
        curveEndY = endY
        curveProgress = 0f
        val speed = if (isSprinting) 3.4f else 1.75f
        curveStepDelta = (speed / (dist * 1.12f).coerceAtLeast(1f)).coerceIn(0.06f, 0.34f)
        curveActive = true
        swimHeadingRad = atan2(cy - startY, cx - startX)
    }

    internal fun spawnRipple(wx: Float, wy: Float, maxTicks: Int = GoosePondWorldEngine.TAP_RIPPLE_TICKS) {
        if (!wx.isFinite() || !wy.isFinite()) return
        rippleX[rippleHead] = wx
        rippleY[rippleHead] = wy
        rippleTicksLeft[rippleHead] = maxTicks.coerceAtLeast(1)
        rippleMaxTicks[rippleHead] = maxTicks.coerceAtLeast(1)
        rippleHead = (rippleHead + 1) % rippleCapacity
    }

    private fun spawnParticle(
        x: Float,
        y: Float,
        vx: Float,
        vy: Float,
        ticks: Int,
        kind: Int,
    ) {
        particleX[particleHead] = x
        particleY[particleHead] = y
        particleVx[particleHead] = vx
        particleVy[particleHead] = vy
        particleTicksLeft[particleHead] = ticks.coerceAtLeast(1)
        particleMaxTicks[particleHead] = ticks.coerceAtLeast(1)
        particleKind[particleHead] = kind
        particleHead = (particleHead + 1) % particleCapacity
    }

    private fun spawnDroplets(wx: Float, wy: Float, count: Int) {
        for (i in 0 until count) {
            val angle = -PI * 0.2 - i * (PI * 0.6 / count.coerceAtLeast(1))
            val speed = 0.9f + (i % 2) * 0.35f
            spawnParticle(
                x = wx,
                y = wy - 1f,
                vx = (cos(angle) * speed).toFloat(),
                vy = (sin(angle) * speed * 1.15f).toFloat(),
                ticks = 5,
                kind = 1,
            )
        }
    }

    private fun spawnGooseTapBurst(gooseX: Float, gooseY: Float, isSwimming: Boolean) {
        spawnRipple(gooseX, gooseY, GoosePondWorldEngine.HONK_BURST_TICKS)
        // 5 pixel feather puff particles bursting outward
        for (i in 0 until 5) {
            val angle = -PI * 0.15 - i * (PI * 0.70 / 4.0)
            val speed = 0.85f + (i % 2) * 0.45f
            spawnParticle(
                x = gooseX + (i - 2) * 1.2f,
                y = gooseY - 10f,
                vx = (cos(angle) * speed).toFloat(),
                vy = (sin(angle) * speed * 0.7f - 0.3f).toFloat(),
                ticks = 7,
                kind = 0,
            )
        }
        if (isSwimming) {
            spawnDroplets(gooseX, gooseY, count = 4)
        }
    }

    private fun spawnPeckSplash(wx: Float, wy: Float) {
        spawnRipple(wx, wy, maxTicks = 5)
        spawnDroplets(wx, wy, count = 3)
    }

    private fun spawnLandmarkReaction(anchorX: Float, anchorY: Float) {
        spawnRipple(anchorX, anchorY, maxTicks = 5)
        for (i in 0 until 3) {
            val angle = -PI * 0.25 - i * (PI * 0.5 / 2.0)
            spawnParticle(
                x = anchorX,
                y = anchorY - 4f,
                vx = (cos(angle) * 0.8f).toFloat(),
                vy = (sin(angle) * 0.8f).toFloat(),
                ticks = 5,
                kind = 2,
            )
        }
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

private fun lerpAngleRad(fromRad: Float, toRad: Float, t: Float): Float {
    var diff = (toRad - fromRad) % (2f * PI.toFloat())
    if (diff > PI.toFloat()) diff -= 2f * PI.toFloat()
    if (diff < -PI.toFloat()) diff += 2f * PI.toFloat()
    return fromRad + diff * t.coerceIn(0f, 1f)
}

internal fun samplePlayableWaterPoint(
    projection: PondSceneProjection,
    screenX: Float,
    screenY: Float,
): PondScenePoint? {
    if (!screenX.isFinite() || !screenY.isFinite()) return null
    val (col, row) = projection.cellAt(PondScenePoint(screenX, screenY))
    if (!projection.isPlayable(col, row)) return null
    val world = projection.worldAtCell(col, row)
    return world.takeIf { GoosePondWorldEngine.pondSignedDepth(it.x, it.y) > 0f }
}

internal suspend fun runFeedCrumbSplashSequence(
    holder: PondWorldSessionHolder,
    tickState: MutableIntState,
    onCrumbLanded: (Int) -> Unit,
) {
    for (i in 0 until POND_FEED_CRUMB_COUNT) {
        if (i > 0) delay(150L)
        holder.markCrumbLanded(i)
        tickState.intValue = (tickState.intValue + 1) and 0x7FFF
        onCrumbLanded(i)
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
    sleepPoints: List<CorePoint>,
    chargePoints: List<CorePoint>,
    effortPoints: List<CorePoint>,
    zone: ZoneId,
): PondLandmarkUnlockInputs {
    val activeStacks = store.listStack().count { it.active }
    val trials = store.listTrials()
    val evidence = store.listEvidence()
    val panels = store.listBiomarkerPanels()
    val sailingSessions = store.listSailingSessions()
    val hasCustomHalfLife = store.getCompoundOverride(ClinicalCatalog.CAFFEINE.id) != null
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
                strain = com.noop.domain.GooseLogic.resolveSessionStrain21(w),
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
    var sleepPts: List<CorePoint> = emptyList()
    var chargePts: List<CorePoint> = emptyList()
    var effortPts: List<CorePoint> = emptyList()
    val fromIso = selectedDate.minusDays(POND_HISTORY_LOOKBACK_DAYS).toString()
    val toIso = selectedDate.toString()
    try {
        val triplet = GooseStoreGateway.readPondSeriesTripletBlocking(context, fromIso, toIso)
        sleepPts = triplet.first
        chargePts = triplet.second
        effortPts = triplet.third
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
        recordPondVisitEnvelopeBlocking(context, store, toIso)
        inputs
    } catch (_: Throwable) {
        PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList()))
    }
}

private fun recordPondVisitEnvelopeBlocking(context: Context, store: BiohackStore, dayIso: String) {
    try {
        val sampleActive = GooseSampleSandbox.isSampleActive(context)
        val admission = if (sampleActive) NoopApplication.writerAdmissionOrNull(context) else null
        val existingRaw = if (sampleActive) {
            admission?.readSampleTwinStateJson(POND_WORLD_STATE_KEY)
        } else {
            store.readTwinStateJson(POND_WORLD_STATE_KEY)
        }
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
            if (sampleActive) {
                admission?.writeSampleTwinStateJson(POND_WORLD_STATE_KEY, next)
            } else {
                store.writeTwinStateJson(
                    payloadJson = next,
                    updatedEpochSec = GooseSessionClocks.current().nowSec(),
                    schemaVersion = 1,
                    key = POND_WORLD_STATE_KEY,
                )
            }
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
    periodMs: Long = GoosePondWorldEngine.WORLD_TICK_PERIOD_MS,
) {
    if (!shouldRunPondWorldTicker(lifecycleResumed = true, reducedMotion = reducedMotion)) return
    while (true) {
        delay(periodMs)
        holder.stepWorldTick(snapshot, plan, vaultSeed)
        tickState.intValue = (tickState.intValue + 1) and 0x7FFF
    }
}

@Composable
private fun rememberPondTilesBitmap(): ImageBitmap =
    ImageBitmap.imageResource(R.drawable.goose_pond_tiles)

internal fun resolvePondBioluminescentColor(
    snapshot: GooseTwinSignalSnapshot,
    tokens: GooseTokens,
    overrideColor: Color = Color.Unspecified,
): Color {
    if (overrideColor != Color.Unspecified) return overrideColor
    val trialCompound = snapshot.activeTrial?.takeIf { it.isInActiveInterventionPhase }?.compoundName
    return when {
        snapshot.caffeineActiveNowMg >= 25.0 || snapshot.caffeineAtBedtimeMg >= 50.0 ->
            GooseCompoundColors.forCompound(ClinicalCatalog.CAFFEINE.id, tokens)
        snapshot.ethanolActiveDuringSleep ->
            GooseCompoundColors.forCompound(ClinicalCatalog.ETHANOL.id, tokens)
        !trialCompound.isNullOrBlank() ->
            GooseCompoundColors.forCompound(trialCompound, tokens)
        snapshot.inSleepWindow ->
            tokens.lineBedtime
        snapshot.sailingActiveNow || (snapshot.activeWorkoutZone ?: 0) >= 4 ->
            tokens.signalBurnCool
        snapshot.lastMealEpochSec != null && snapshot.caffeineActiveNowMg < 5.0 ->
            tokens.signalFoodWarm
        else ->
            tokens.signalLabActive
    }
}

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
    bioluminescentColor: Color = Color.Unspecified,
) {
    val context = LocalContext.current
    val hostView = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val tokens = GooseTheme.tokens
    val resolvedBioluminescent = resolvePondBioluminescentColor(snapshot, tokens, bioluminescentColor)
    val twinAtlas = rememberTwinAtlasBitmap()
    val pondTiles = rememberPondTilesBitmap()
    val reducedMotion = LocalGooseReducedMotion.current || remember(context) {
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
        val prevUnlocked = unlockedCount
        val zone = GooseSessionClocks.current().zone
        val loadedInputs = GooseStoreGateway.withBiohackStore(context, "the pond") { store ->
            readPondUnlockInputsBlocking(context, store, selectedDate, workouts, zone)
        }.orNull()
        ensureActive()
        val projected = GoosePondWorldEngine.projectLandmarks(loadedInputs ?: return@LaunchedEffect, snapshot)
        inspectorCard = holder.applyLoadedUnlocks(projected, snapshot, plan, vaultSeed)
        val nextUnlocked = projected.values.count { it.isUnlocked }
        unlockedCount = nextUnlocked
        tickState.intValue = (tickState.intValue + 1) and 0x7FFF
        if (nextUnlocked > prevUnlocked) {
            GoosePiezoSynth.play(context, GoosePiezoPatch.UNLOCK_CHIRP, hostView)
        }
    }

    val batterySaverOn = rememberBatterySaverOn().value
    LaunchedEffect(lifecycleOwner, holder, reducedMotion, snapshot, plan, vaultSeed, batterySaverOn) {
        if (reducedMotion) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            runPondWorldTickerLoop(holder, snapshot, plan, vaultSeed, tickState, periodMs = GooseBatterySaverCadence.pondTickPeriodMs(batterySaverOn))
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
    var feedPulseSeq by remember { mutableIntStateOf(0) }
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
        LaunchedEffect(feedPulseSeq) {
            if (feedPulseSeq <= 0 || plan.state == TwinStateId.OFF_WRIST) return@LaunchedEffect
            runFeedCrumbSplashSequence(holder, tickState) {
                GoosePiezoSynth.play(context, GoosePiezoPatch.WATER_PLOP, view)
            }
        }
        GoosePondWindowContent(
            snapshot = snapshot,
            plan = plan,
            holder = holder,
            twinAtlas = twinAtlas,
            pondTiles = pondTiles,
            mono = monoLeica1Bit,
            tickState = tickState,
            inspectOpen = inspectOpen,
            bioluminescentColor = resolvedBioluminescent,
            onInspect = {
                GoosePiezoSynth.play(context, GoosePiezoPatch.CRANK_CLICK, view)
                inspectOpen = !inspectOpen
            },
            onWeatherTick = {
                GoosePiezoSynth.play(context, GoosePiezoPatch.CRANK_CLICK, view)
            },
            onHoverLandmarkTick = {
                GoosePiezoSynth.play(context, GoosePiezoPatch.CRANK_CLICK, view)
            },
            onWaterDrag = { worldPt, playPlop ->
                holder.recordDragWakePoint(worldPt.x, worldPt.y, plan)
                tickState.intValue = (tickState.intValue + 1) and 0x7FFF
                if (playPlop) {
                    GoosePiezoSynth.play(context, GoosePiezoPatch.WATER_PLOP, view)
                }
            },
            onHit = { hit, feed ->
                val (outcome, card) = holder.handleSceneHit(hit, feed, snapshot, plan)
                inspectorCard = card
                tickState.intValue = (tickState.intValue + 1) and 0x7FFF
                when {
                    feed -> feedPulseSeq++
                    hit is PondSceneHit.Landmark -> {
                        inspectOpen = true
                        GoosePiezoSynth.playCue(context, outcome.piezoCue, view)
                    }
                    hit is PondSceneHit.Ground &&
                        GoosePondWorldEngine.pondSignedDepth(hit.point.x, hit.point.y) > 0f -> {
                        GoosePiezoSynth.play(context, GoosePiezoPatch.WATER_PLOP, view)
                    }
                    else -> GoosePiezoSynth.playCue(context, outcome.piezoCue, view)
                }
            },
            onDismiss = {
                GoosePiezoSynth.play(context, GoosePiezoPatch.CRANK_CLICK, view)
                onDismiss()
            },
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
internal fun GoosePondWindowContent(
    snapshot: GooseTwinSignalSnapshot,
    plan: TwinRenderPlan,
    holder: PondWorldSessionHolder,
    twinAtlas: ImageBitmap,
    pondTiles: ImageBitmap,
    mono: Boolean,
    tickState: IntState,
    inspectOpen: Boolean,
    bioluminescentColor: Color,
    onInspect: () -> Unit,
    onWeatherTick: () -> Unit,
    onHoverLandmarkTick: () -> Unit,
    onWaterDrag: (PondScenePoint, Boolean) -> Unit = { _, _ -> },
    onHit: (PondSceneHit, Boolean) -> Unit,
    onDismiss: () -> Unit,
    inspect: @Composable () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val isNight = GoosePondWorldEngine.isNightBackdrop(snapshot, plan)
    val ecology = GoosePondWorldEngine.resolveEcologyTier(snapshot)
    val weather = remember { mutableStateOf(PondWeather.Still) }
    val hoveredLandmark = remember { mutableStateOf<PondLandmarkId?>(null) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val landscape = viewport.width > viewport.height
    var dockSize by remember(landscape) { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val marginPx = with(density) { PondHudMargin.roundToPx() }
    val safeDrawing = WindowInsets.safeDrawing
    val topSafeInsetPx = maxOf(WindowInsets.statusBars.getTop(density), safeDrawing.getTop(density))
    val reserveBottom = if (landscape) 0 else dockSize.height + safeDrawing.getBottom(density) + 2 * marginPx
    val reserveEnd = if (landscape) dockSize.width + safeDrawing.getRight(density, LayoutDirection.Ltr) + 2 * marginPx else 0
    val projection = remember(viewport, dockSize, reserveBottom, reserveEnd) {
        if (dockSize == IntSize.Zero) null
        else PondSceneProjection.create(viewport.width, viewport.height, reserveBottom, reserveEnd)
    }
    val onHitState by rememberUpdatedState(onHit)
    val onWaterDragState by rememberUpdatedState(onWaterDrag)
    val onHoverTickState by rememberUpdatedState(onHoverLandmarkTick)
    val offWrist = plan.state == TwinStateId.OFF_WRIST

    Box(Modifier.fillMaxSize().background(tokens.surfaceVoid).onSizeChanged { viewport = it }) {
        GoosePondScene(
            modifier = Modifier.pointerInput(projection, holder, offWrist) {
                val touchPx = 48.dp.toPx()
                val touchSlop = viewConfiguration.touchSlop
                var activePointerId = PointerId(-1L)
                var downPos = Offset.Zero
                var dragging = false
                var lastDragWorld = PondScenePoint(Float.NaN, Float.NaN)
                var lastPlopUptimeMs = 0L

                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        val p = projection
                        val primary = event.changes.firstOrNull { it.id == activePointerId }
                            ?: event.changes.firstOrNull()
                        when (event.type) {
                            PointerEventType.Enter, PointerEventType.Move -> {
                                val pos = primary?.position
                                if (primary != null && primary.pressed && activePointerId.value != -1L) {
                                    val moved = hypot(primary.position.x - downPos.x, primary.position.y - downPos.y)
                                    if (!dragging && moved > touchSlop) {
                                        dragging = true
                                        hoveredLandmark.value = null
                                        if (p != null) {
                                            samplePlayableWaterPoint(p, downPos.x, downPos.y)?.let { startPt ->
                                                lastDragWorld = startPt
                                                val nowMs = SystemClock.uptimeMillis()
                                                val playPlop = nowMs - lastPlopUptimeMs >= 95L
                                                if (playPlop) lastPlopUptimeMs = nowMs
                                                onWaterDragState(startPt, playPlop)
                                            }
                                        }
                                    }
                                    if (dragging && p != null) {
                                        val sampled = samplePlayableWaterPoint(p, primary.position.x, primary.position.y)
                                        if (sampled != null) {
                                            val distLast = if (lastDragWorld.x.isFinite()) {
                                                hypot(sampled.x - lastDragWorld.x, sampled.y - lastDragWorld.y)
                                            } else {
                                                Float.MAX_VALUE
                                            }
                                            if (distLast >= 2.2f) {
                                                lastDragWorld = sampled
                                                val nowMs = SystemClock.uptimeMillis()
                                                val playPlop = nowMs - lastPlopUptimeMs >= 95L
                                                if (playPlop) lastPlopUptimeMs = nowMs
                                                onWaterDragState(sampled, playPlop)
                                            }
                                        }
                                        primary.consume()
                                    } else if (p != null && pos != null) {
                                        val next = findHoveredLandmark(p, PondScenePoint(pos.x, pos.y), touchPx, holder.landmarks)
                                        if (next != hoveredLandmark.value) {
                                            hoveredLandmark.value = next
                                            if (next != null) onHoverTickState()
                                        }
                                    }
                                } else if (p != null && pos != null) {
                                    val next = findHoveredLandmark(p, PondScenePoint(pos.x, pos.y), touchPx, holder.landmarks)
                                    if (next != hoveredLandmark.value) {
                                        hoveredLandmark.value = next
                                        if (next != null) onHoverTickState()
                                    }
                                }
                            }
                            PointerEventType.Press -> {
                                val down = event.changes.firstOrNull { it.pressed } ?: primary
                                if (down != null) {
                                    activePointerId = down.id
                                    downPos = down.position
                                    dragging = false
                                    lastDragWorld = PondScenePoint(Float.NaN, Float.NaN)
                                    if (p != null) {
                                        val next = findHoveredLandmark(p, PondScenePoint(down.position.x, down.position.y), touchPx, holder.landmarks)
                                        if (next != hoveredLandmark.value) {
                                            hoveredLandmark.value = next
                                            if (next != null) onHoverTickState()
                                        }
                                    }
                                }
                            }
                            PointerEventType.Release -> {
                                val released = event.changes.firstOrNull { it.id == activePointerId } ?: primary
                                val wasDragging = dragging
                                val releasePos = released?.position
                                hoveredLandmark.value = null
                                activePointerId = PointerId(-1L)
                                dragging = false
                                lastDragWorld = PondScenePoint(Float.NaN, Float.NaN)
                                if (!wasDragging && p != null && releasePos != null) {
                                    val hit = classifyPondSceneTap(
                                        p,
                                        PondScenePoint(releasePos.x, releasePos.y),
                                        touchPx,
                                        holder.worldState,
                                        holder.landmarks,
                                        offWrist,
                                    )
                                    if (hit != null) onHitState(hit, false)
                                }
                            }
                            PointerEventType.Exit -> {
                                if (!dragging) hoveredLandmark.value = null
                            }
                            else -> {
                                if (primary != null && !primary.pressed && activePointerId.value != -1L) {
                                    activePointerId = PointerId(-1L)
                                    dragging = false
                                    hoveredLandmark.value = null
                                }
                            }
                        }
                    }
                }
            },
            projection = projection,
            holder = holder,
            plan = plan,
            ecology = ecology,
            isNight = isNight,
            mono = mono,
            twinAtlas = twinAtlas,
            pondTiles = pondTiles,
            tick = tickState,
            weather = weather,
            bioluminescentColor = bioluminescentColor,
            hoveredLandmark = hoveredLandmark,
            topSafeInsetPx = topSafeInsetPx,
        )
        GoosePondHud(
            snapshot, plan, isNight, landscape, inspectOpen, weather.value, dockSize,
            onDockSize = { dockSize = it },
            onFeed = { onHit(PondSceneHit.Ground(PondScenePoint(96f, 62f)), true) },
            onHonk = { onHit(PondSceneHit.Goose, false) },
            onWeather = {
                onWeatherTick()
                weather.value = PondWeather.entries[(weather.value.ordinal + 1) % PondWeather.entries.size]
            },
            onInspect = onInspect,
            onDismiss = onDismiss,
            inspect = inspect,
        )
        // This window covers the shell and its mark, so it has one of its own.
        LocalGooseSampleData.current?.let { open ->
            GooseChip(
                GooseStrapState.Sample,
                Modifier.align(Alignment.TopStart).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Start))
                    .padding(horizontal = GooseSpacing.PageMargin),
                open = open,
            )
        }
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
